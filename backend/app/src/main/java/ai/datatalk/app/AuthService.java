package ai.datatalk.app;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.annotation.Id;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
class AuthService {
    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    static final String USERS = "users";
    static final String SESSIONS = "refreshTokens";
    static final String TOKENS = "authTokens";
    static final String WORKSPACES = "workspaces";
    private static final String ADMIN_ID = "initial-administrator";
    private static final String DEFAULT_WORKSPACE = "default-workspace";
    private static final Duration REMEMBERED_SESSION = Duration.ofDays(30);
    private static final Duration BROWSER_SESSION = Duration.ofHours(12);
    private static final Duration VERIFICATION_LIFETIME = Duration.ofHours(24);
    private static final Duration RESET_LIFETIME = Duration.ofHours(1);
    private static final Duration MAIL_INTERVAL = Duration.ofSeconds(60);

    private final SecureRandom secureRandom = new SecureRandom();
    private final PasswordEncoder passwords;
    private final MongoTemplate mongo;
    private final AccessTokens tokens;
    private final MailService mail;
    private final String setupToken;
    private final String dummyPasswordHash;
    private final boolean registrationEnabled;
    private final String verificationMode;
    /** A rotated refresh token presented again after this window is treated as stolen and ends the session. */
    private final Duration reuseGrace;

    AuthService(MongoTemplate mongo, PasswordEncoder passwords, AccessTokens tokens, MailService mail,
                @Value("${INITIAL_ADMIN_SETUP_TOKEN:}") String setupToken,
                @Value("${AUTH_REGISTRATION_ENABLED:true}") boolean registrationEnabled,
                @Value("${AUTH_EMAIL_VERIFICATION:auto}") String verificationMode,
                @Value("${AUTH_REFRESH_REUSE_GRACE_SECONDS:20}") long reuseGraceSeconds) {
        this.reuseGrace = Duration.ofSeconds(reuseGraceSeconds);
        this.mongo = mongo;
        this.passwords = passwords;
        this.tokens = tokens;
        this.mail = mail;
        this.setupToken = setupToken;
        this.registrationEnabled = registrationEnabled;
        this.verificationMode = verificationMode.strip().toLowerCase(Locale.ROOT);
        if (!List.of("auto", "required", "disabled").contains(this.verificationMode)) {
            throw new IllegalArgumentException("AUTH_EMAIL_VERIFICATION must be auto, required or disabled.");
        }
        if ("required".equals(this.verificationMode) && !mail.available()) {
            log.warn("AUTH_EMAIL_VERIFICATION=required but e-mail is not configured (SMTP_HOST and APP_PUBLIC_URL); "
                + "new accounts cannot be verified.");
        }
        dummyPasswordHash = passwords.encode(randomToken());
    }

    boolean registrationEnabled() {
        return registrationEnabled;
    }

    /** "auto" requires verification whenever account e-mail can actually be delivered. */
    boolean verificationRequired() {
        return switch (verificationMode) {
            case "required" -> true;
            case "disabled" -> false;
            default -> mail.available();
        };
    }

    boolean passwordResetAvailable() {
        return mail.available();
    }

    boolean setupRequired() {
        return !mongo.exists(query(where("_id").is(ADMIN_ID)), Account.class, USERS);
    }

    SessionResponse setup(String email, String password, String displayName, String suppliedToken, Client client) {
        if (setupToken.length() < 32) {
            throw ApiException.unavailable("SETUP_DISABLED", "Initial setup requires a configured setup token.");
        }
        if (suppliedToken == null || !MessageDigest.isEqual(
            setupToken.getBytes(StandardCharsets.UTF_8), suppliedToken.getBytes(StandardCharsets.UTF_8))) {
            throw ApiException.forbidden("The setup token is invalid.");
        }
        if (!setupRequired()) {
            throw ApiException.conflict("An administrator has already completed setup.");
        }
        requirePassword(password);
        var account = insert(new Account(ADMIN_ID, DEFAULT_WORKSPACE, normalizeEmail(email), displayName.strip(),
            passwords.encode(password), Role.OWNER, true, Instant.now(), PlatformRole.SUPER_ADMIN, true, false, null));
        createWorkspace(DEFAULT_WORKSPACE, account, "Default workspace", false);
        return open(account, false, client);
    }

    /** Self-service sign-up. Every new user owns a personal workspace and holds the platform role USER. */
    Registration register(String email, String password, String displayName, boolean remember, Client client) {
        if (!registrationEnabled) {
            throw new ApiException(HttpStatus.FORBIDDEN, "REGISTRATION_DISABLED",
                "Sign-up is turned off on this instance. Ask your administrator for an account.");
        }
        requirePassword(password);
        String normalized = normalizeEmail(email);
        boolean verify = verificationRequired();
        Account existing = byEmail(normalized);
        if (existing != null) {
            passwords.encode(password); // match the cost of a real sign-up so timing does not reveal the account
            if (!verify) {
                throw ApiException.conflict("An account with this email already exists. Sign in instead.");
            }
            // Same response as a new sign-up, so the form does not reveal which addresses have accounts.
            mail.send(existing.email(), "Your DataTalk AI account", "Someone tried to create a DataTalk AI account with "
                + "this email address, but you already have one. If this was you, sign in or reset your password.",
                "Sign in", mail.link("/login"), "If you did not request this, you can ignore this message.");
            return new Registration(true, null);
        }
        String userId = UUID.randomUUID().toString();
        Account account;
        try {
            account = insert(new Account(userId, UUID.randomUUID().toString(), normalized, displayName.strip(),
                passwords.encode(password), Role.OWNER, true, Instant.now(), PlatformRole.USER, !verify, false, null));
        } catch (ApiException duplicate) {
            if (!verify) {
                throw duplicate;
            }
            return new Registration(true, null);
        }
        createWorkspace(account.workspaceId(), account, "Personal workspace", true);
        if (verify) {
            sendVerification(account);
            return new Registration(true, null);
        }
        return new Registration(false, open(account, remember, client));
    }

    SessionResponse login(String email, String password, boolean remember, Client client) {
        Account account = byEmail(normalizeEmail(email));
        String hash = account == null || account.passwordHash() == null ? dummyPasswordHash : account.passwordHash();
        boolean matches = validPasswordSize(password) && passwords.matches(password, hash);
        if (!matches || account == null || account.passwordHash() == null || !account.enabled()) {
            throw ApiException.unauthorized("The email or password is incorrect.");
        }
        if (!account.verified() && verificationRequired()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "EMAIL_NOT_VERIFIED",
                "Verify your email address first. We can send you a new verification link.");
        }
        return open(account, remember, client);
    }

    SessionResponse verifyEmail(String token, Client client) {
        AuthToken consumed = consume(token, Purpose.VERIFY_EMAIL);
        Account account = mongo.findAndModify(query(where("_id").is(consumed.userId())),
            new Update().set("emailVerified", true), FindAndModifyOptions.options().returnNew(true), Account.class, USERS);
        if (account == null || !account.enabled()) {
            throw invalidLink();
        }
        mongo.remove(query(where("userId").is(account.id()).and("purpose").is(Purpose.VERIFY_EMAIL)), AuthToken.class, TOKENS);
        return open(account, false, client);
    }

    void resendVerification(String email) {
        Account account = byEmail(normalizeEmail(email));
        if (account != null && account.enabled() && !account.verified() && account.passwordHash() != null
            && verificationRequired() && !recentlyMailed(account.id(), Purpose.VERIFY_EMAIL)) {
            sendVerification(account);
        }
    }

    void forgotPassword(String email) {
        if (!mail.available()) {
            throw ApiException.unavailable("PASSWORD_RESET_UNAVAILABLE",
                "Password reset by email is not configured on this instance. Ask your administrator to reset it.");
        }
        Account account = byEmail(normalizeEmail(email));
        if (account == null || !account.enabled() || recentlyMailed(account.id(), Purpose.RESET_PASSWORD)) {
            return;
        }
        String token = issue(account.id(), Purpose.RESET_PASSWORD, RESET_LIFETIME);
        mail.send(account.email(), "Reset your DataTalk AI password", "We received a request to reset the password "
            + "for your DataTalk AI account. The link is valid for one hour and can be used once.", "Choose a new password",
            mail.link("/reset-password?token=" + token), "If you did not request this, you can ignore this message; "
            + "your password stays unchanged.");
    }

    void resetPassword(String token, String password) {
        requirePassword(password);
        AuthToken consumed = consume(token, Purpose.RESET_PASSWORD);
        // Following the link proves control of the mailbox, so the address also counts as verified.
        var result = mongo.updateFirst(query(where("_id").is(consumed.userId()).and("enabled").is(true)),
            new Update().set("passwordHash", passwords.encode(password)).set("emailVerified", true), Account.class, USERS);
        if (result.getMatchedCount() == 0) {
            throw invalidLink();
        }
        mongo.remove(query(where("userId").is(consumed.userId()).and("purpose").is(Purpose.RESET_PASSWORD)), AuthToken.class, TOKENS);
        mongo.remove(query(where("userId").is(consumed.userId())), Session.class, SESSIONS);
    }

    void changePassword(AuthenticatedUser actor, String current, String replacement, String currentSessionId) {
        Account account = account(actor);
        if (account.passwordHash() != null
            && (!validPasswordSize(current) || !passwords.matches(current, account.passwordHash()))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CURRENT_PASSWORD", "The current password is incorrect.");
        }
        requirePassword(replacement);
        mongo.updateFirst(query(where("_id").is(account.id())), new Update().set("passwordHash", passwords.encode(replacement)),
            Account.class, USERS);
        revokeOtherSessions(actor, currentSessionId);
    }

    AuthenticatedUser updateProfile(AuthenticatedUser actor, String displayName) {
        return mongo.findAndModify(query(where("_id").is(actor.id())), new Update().set("displayName", displayName.strip()),
            FindAndModifyOptions.options().returnNew(true), Account.class, USERS).identity();
    }

    AuthenticatedUser completeOnboarding(AuthenticatedUser actor) {
        return mongo.findAndModify(query(where("_id").is(actor.id())), new Update().set("onboarded", true),
            FindAndModifyOptions.options().returnNew(true), Account.class, USERS).identity();
    }

    /**
     * Signs in a Google user whose e-mail Google has verified. An existing account with the same address is linked;
     * if that account never verified its address, its password is removed and its sessions ended, so whoever
     * registered the address earlier without owning it cannot keep access.
     */
    SessionResponse googleSignIn(String subject, String email, String name, boolean remember, Client client) {
        Account account = mongo.findOne(query(where("googleSubject").is(subject)), Account.class, USERS);
        if (account == null) {
            String normalized = normalizeEmail(email);
            Account existing = byEmail(normalized);
            if (existing != null) {
                Update link = new Update().set("googleSubject", subject).set("emailVerified", true);
                if (!existing.verified()) {
                    link.unset("passwordHash");
                    mongo.remove(query(where("userId").is(existing.id())), Session.class, SESSIONS);
                }
                account = mongo.findAndModify(query(where("_id").is(existing.id()).and("googleSubject").exists(false)), link,
                    FindAndModifyOptions.options().returnNew(true), Account.class, USERS);
                if (account == null) {
                    throw ApiException.conflict("This email address is linked to a different Google account.");
                }
            } else {
                if (!registrationEnabled) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "REGISTRATION_DISABLED",
                        "Sign-up is turned off on this instance. Ask your administrator for an account.");
                }
                String display = name == null || name.isBlank() ? normalized.substring(0, normalized.indexOf('@')) : name.strip();
                account = insert(new Account(UUID.randomUUID().toString(), UUID.randomUUID().toString(), normalized,
                    display.length() > 120 ? display.substring(0, 120) : display, null, Role.OWNER, true, Instant.now(),
                    PlatformRole.USER, true, false, subject));
                createWorkspace(account.workspaceId(), account, "Personal workspace", true);
            }
        }
        if (!account.enabled()) {
            throw ApiException.unauthorized("This account is disabled.");
        }
        return open(account, remember, client);
    }

    AuthenticatedUser authenticate(String token) {
        Instant now = Instant.now();
        AccessTokens.Claims claims = tokens.verify(token, now);
        if (claims == null || !mongo.exists(query(where("_id").is(claims.sid()).and("userId").is(claims.sub())
            .and("expiresAt").gt(now)), Session.class, SESSIONS)) {
            return null;
        }
        Account account = mongo.findById(claims.sub(), Account.class, USERS);
        return account == null || !account.enabled() ? null : account.identity();
    }

    String sessionId(String accessToken) {
        AccessTokens.Claims claims = accessToken == null ? null : tokens.verify(accessToken, Instant.now());
        return claims == null ? null : claims.sid();
    }

    SessionResponse refresh(String refreshToken, Client client) {
        String oldHash = tokenHash(refreshToken);
        if (oldHash == null) {
            throw ApiException.unauthorized("Sign in again to continue.");
        }
        Instant now = Instant.now();
        String replacement = randomToken();
        Session session = mongo.findAndModify(
            query(where("tokenHash").is(oldHash).and("expiresAt").gt(now)),
            new Update().set("tokenHash", tokenHash(replacement)).set("previousTokenHash", oldHash)
                .set("rotatedAt", now).set("lastUsedAt", now).set("userAgent", client.userAgent()).set("ipAddress", client.ipAddress()),
            FindAndModifyOptions.options().returnNew(true), Session.class, SESSIONS
        );
        if (session == null) {
            detectReuse(oldHash, now);
            throw ApiException.unauthorized("Sign in again to continue.");
        }
        Account account = mongo.findById(session.userId(), Account.class, USERS);
        if (account == null || !account.enabled()) {
            mongo.remove(query(where("_id").is(session.id())), Session.class, SESSIONS);
            throw ApiException.unauthorized("Sign in again to continue.");
        }
        return response(session, account, replacement, now);
    }

    private void detectReuse(String oldHash, Instant now) {
        Session reused = mongo.findOne(query(where("previousTokenHash").is(oldHash)), Session.class, SESSIONS);
        if (reused != null && reused.rotatedAt() != null && !reused.rotatedAt().plus(reuseGrace).isAfter(now)) {
            mongo.remove(query(where("_id").is(reused.id())), Session.class, SESSIONS);
            log.warn("Refresh token reuse detected; session revoked user={} session={}", reused.userId(), reused.id());
        }
    }

    void logout(String accessToken, String refreshToken) {
        String hash = tokenHash(refreshToken);
        if (hash != null) {
            mongo.remove(query(where("tokenHash").is(hash)), Session.class, SESSIONS);
        }
        AccessTokens.Claims claims = accessToken == null ? null : tokens.verify(accessToken, Instant.now());
        if (claims != null) {
            mongo.remove(query(where("_id").is(claims.sid()).and("userId").is(claims.sub())), Session.class, SESSIONS);
        }
    }

    List<SessionView> sessions(AuthenticatedUser actor, String currentSessionId) {
        return mongo.find(query(where("userId").is(actor.id()).and("expiresAt").gt(Instant.now()))
                .with(Sort.by(Sort.Direction.DESC, "lastUsedAt")).limit(50), Session.class, SESSIONS).stream()
            .map(session -> new SessionView(session.id(), session.userAgent(), session.ipAddress(), session.createdAt(),
                session.lastUsedAt(), session.expiresAt(), session.remember(), session.id().equals(currentSessionId)))
            .toList();
    }

    void revokeSession(AuthenticatedUser actor, String id) {
        if (mongo.remove(query(where("_id").is(id).and("userId").is(actor.id())), Session.class, SESSIONS).getDeletedCount() == 0) {
            throw ApiException.notFound("This session does not exist.");
        }
    }

    long revokeOtherSessions(AuthenticatedUser actor, String currentSessionId) {
        var criteria = where("userId").is(actor.id());
        if (currentSessionId != null) {
            criteria = criteria.and("_id").ne(currentSessionId);
        }
        return mongo.remove(query(criteria), Session.class, SESSIONS).getDeletedCount();
    }

    WorkspaceView workspace(AuthenticatedUser actor) {
        WorkspaceView workspace = mongo.findById(actor.workspaceId(), WorkspaceView.class, WORKSPACES);
        return workspace != null ? workspace
            : new WorkspaceView(actor.workspaceId(), "Default workspace", null, false, null);
    }

    List<AuthenticatedUser> members(AuthenticatedUser actor) {
        actor.requireAdmin();
        return mongo.find(query(where("workspaceId").is(actor.workspaceId()))
            .with(Sort.by("displayName")).limit(100), Account.class, USERS)
            .stream().map(Account::identity).toList();
    }

    AuthenticatedUser addMember(AuthenticatedUser actor, String email, String password, String name, Role role) {
        actor.requireAdmin();
        if (role == Role.OWNER) {
            throw ApiException.badRequest("INVALID_ROLE", "A workspace has a single owner. Choose Administrator, Analyst or Viewer.");
        }
        requirePassword(password);
        // On a public instance a member's address is unconfirmed until they verify it themselves.
        boolean verified = actor.platformAdmin() || !verificationRequired();
        var account = insert(new Account(UUID.randomUUID().toString(), actor.workspaceId(), normalizeEmail(email), name.strip(),
            passwords.encode(password), role, true, Instant.now(), PlatformRole.USER, verified, false, null));
        if (!verified) {
            sendVerification(account);
        }
        return account.identity();
    }

    AuthenticatedUser setRole(AuthenticatedUser actor, String id, Role role) {
        actor.requireAdmin();
        if (role == Role.OWNER) {
            throw ApiException.badRequest("INVALID_ROLE", "Ownership cannot be assigned here.");
        }
        if (ADMIN_ID.equals(id) || actor.id().equals(id)) {
            throw ApiException.forbidden("The primary administrator and your own account role are protected.");
        }
        var updated = mongo.findAndModify(query(where("_id").is(id).and("workspaceId").is(actor.workspaceId())
                .and("role").ne(Role.OWNER)),
            new Update().set("role", role), FindAndModifyOptions.options().returnNew(true), Account.class, USERS);
        if (updated == null) {
            throw ApiException.notFound("This workspace member does not exist or is the workspace owner.");
        }
        return updated.identity();
    }

    private void sendVerification(Account account) {
        String token = issue(account.id(), Purpose.VERIFY_EMAIL, VERIFICATION_LIFETIME);
        mail.send(account.email(), "Verify your DataTalk AI email address", "Welcome to DataTalk AI, "
            + account.displayName() + ". Confirm your email address to finish creating your account. "
            + "The link is valid for 24 hours.", "Verify email address", mail.link("/verify-email?token=" + token),
            "If you did not create this account, you can ignore this message.");
    }

    private String issue(String userId, Purpose purpose, Duration lifetime) {
        String token = randomToken();
        Instant now = Instant.now();
        mongo.insert(new AuthToken(tokenHash(token), userId, purpose, now, now.plus(lifetime)), TOKENS);
        return token;
    }

    private boolean recentlyMailed(String userId, Purpose purpose) {
        return mongo.exists(query(where("userId").is(userId).and("purpose").is(purpose)
            .and("createdAt").gt(Instant.now().minus(MAIL_INTERVAL))), AuthToken.class, TOKENS);
    }

    private AuthToken consume(String token, Purpose purpose) {
        String hash = tokenHash(token);
        AuthToken consumed = hash == null ? null : mongo.findAndRemove(query(where("_id").is(hash).and("purpose").is(purpose)
            .and("expiresAt").gt(Instant.now())), AuthToken.class, TOKENS);
        if (consumed == null) {
            throw invalidLink();
        }
        return consumed;
    }

    private static ApiException invalidLink() {
        return ApiException.badRequest("INVALID_LINK", "This link is invalid or has expired. Request a new one.");
    }

    private Account byEmail(String normalizedEmail) {
        return mongo.findOne(query(where("email").is(normalizedEmail)), Account.class, USERS);
    }

    private Account account(AuthenticatedUser actor) {
        Account account = mongo.findById(actor.id(), Account.class, USERS);
        if (account == null) {
            throw ApiException.unauthorized("Sign in again to continue.");
        }
        return account;
    }

    private Account insert(Account account) {
        try {
            return mongo.insert(account, USERS);
        } catch (DuplicateKeyException error) {
            throw ApiException.conflict("An account with this email already exists.");
        }
    }

    private void createWorkspace(String id, Account owner, String name, boolean personal) {
        if (!mongo.exists(query(where("_id").is(id)), WorkspaceView.class, WORKSPACES)) {
            mongo.insert(new WorkspaceView(id, name, owner.id(), personal, Instant.now()), WORKSPACES);
        }
    }

    private SessionResponse open(Account account, boolean remember, Client client) {
        Instant now = Instant.now();
        String value = randomToken();
        Session session = mongo.insert(new Session(UUID.randomUUID().toString(), account.id(), tokenHash(value), null,
            now.plus(remember ? REMEMBERED_SESSION : BROWSER_SESSION), now, now, null, client.userAgent(), client.ipAddress(),
            remember), SESSIONS);
        return response(session, account, value, now);
    }

    private SessionResponse response(Session session, Account account, String refreshToken, Instant now) {
        // Without "remember me" the cookie lives for the browser session; the server-side expiry still applies.
        Duration lifetime = session.remember() ? Duration.between(now, session.expiresAt()) : null;
        return new SessionResponse(tokens.issue(account.id(), session.id(), now), refreshToken, lifetime, account.identity());
    }

    private static void requirePassword(String password) {
        if (!validPasswordSize(password) || password.length() < 12) {
            throw ApiException.badRequest("INVALID_PASSWORD", "Enter a password with at least 12 characters and at most 72 UTF-8 bytes.");
        }
    }

    static String normalizeEmail(String email) {
        return email.strip().toLowerCase(Locale.ROOT);
    }

    private static boolean validPasswordSize(String password) {
        return password != null && password.getBytes(StandardCharsets.UTF_8).length <= 72 && password.indexOf(0) < 0;
    }

    private String randomToken() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String tokenHash(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) {
            return null;
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    /** Workspace roles. ADMIN is kept for existing installations; new workspaces get an OWNER. */
    public enum Role { OWNER, ADMIN, ANALYST, VIEWER }

    public enum PlatformRole { SUPER_ADMIN, USER }

    enum Purpose { VERIFY_EMAIL, RESET_PASSWORD }

    /** Fields added after the first release are nullable so older documents keep their previous meaning. */
    private record Account(@Id String id, String workspaceId, String email, String displayName,
                           String passwordHash, Role role, boolean enabled, Instant createdAt,
                           PlatformRole platformRole, Boolean emailVerified, Boolean onboarded, String googleSubject) {
        boolean verified() {
            return emailVerified == null || emailVerified;
        }

        AuthenticatedUser identity() {
            PlatformRole platform = platformRole != null ? platformRole
                : ADMIN_ID.equals(id) ? PlatformRole.SUPER_ADMIN : PlatformRole.USER;
            return new AuthenticatedUser(id, workspaceId, email, displayName, role.name(), platform.name(),
                onboarded == null || onboarded, passwordHash != null, googleSubject != null);
        }
    }

    private record Session(@Id String id, String userId, String tokenHash, String previousTokenHash, Instant expiresAt,
                           Instant createdAt, Instant lastUsedAt, Instant rotatedAt, String userAgent, String ipAddress,
                           boolean remember) {}

    private record AuthToken(@Id String id, String userId, Purpose purpose, Instant createdAt, Instant expiresAt) {}

    record WorkspaceView(@Id String id, String name, String ownerId, boolean personal, Instant createdAt) {}

    record SessionView(String id, String userAgent, String ipAddress, Instant createdAt, Instant lastUsedAt,
                       Instant expiresAt, boolean remembered, boolean current) {}

    record Registration(boolean verificationRequired, SessionResponse session) {}

    record Client(String userAgent, String ipAddress) {
        static final Client UNKNOWN = new Client(null, null);
    }

    record SessionResponse(String accessToken, String refreshToken, Duration cookieLifetime, AuthenticatedUser user) {}
}
