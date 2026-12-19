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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.annotation.Id;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
class AuthService {
    private static final String USERS = "users";
    private static final String SESSIONS = "refreshTokens";
    static final String LINK_TICKETS = "linkTickets";
    static final Duration LINK_TICKET_LIFETIME = Duration.ofSeconds(120);
    private static final String ADMIN_ID = "initial-administrator";
    private static final String DEFAULT_WORKSPACE = "default-workspace";
    private static final Duration SESSION_DURATION = Duration.ofDays(7);
    private final SecureRandom secureRandom = new SecureRandom();
    private final PasswordEncoder passwords;
    private final MongoTemplate mongo;
    private final AccessTokens tokens;
    private final String setupToken;
    private final String dummyPasswordHash;
    private final Workspaces workspaces;
    private final PublicSettings settings;

    AuthService(MongoTemplate mongo, PasswordEncoder passwords, AccessTokens tokens, Workspaces workspaces,
                PublicSettings settings, @Value("${INITIAL_ADMIN_SETUP_TOKEN:}") String setupToken) {
        this.mongo = mongo;
        this.workspaces = workspaces;
        this.settings = settings;
        this.passwords = passwords;
        this.tokens = tokens;
        this.setupToken = setupToken;
        dummyPasswordHash = passwords.encode(randomToken());
    }

    boolean setupRequired() {
        return !mongo.exists(query(where("_id").is(ADMIN_ID)), Account.class, USERS);
    }

    SessionResponse setup(String email, String password, String displayName, String suppliedToken) {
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
        var account = create(ADMIN_ID, DEFAULT_WORKSPACE, email, password, displayName, Role.ADMIN);
        return openSession(account);
    }

    SessionResponse login(String email, String password) {
        Account account = mongo.findOne(query(where("email").is(normalizeEmail(email))), Account.class, USERS);
        String hash = account == null || account.passwordHash() == null ? dummyPasswordHash : account.passwordHash();
        boolean matches = validPasswordSize(password) && passwords.matches(password, hash)
            && account != null && account.passwordHash() != null;
        if (!matches || account == null || !account.enabled()) {
            throw ApiException.unauthorized("The email or password is incorrect.");
        }
        return openSession(account);
    }

    AuthenticatedUser authenticate(String token) {
        Instant now = Instant.now();
        AccessTokens.Claims claims = tokens.verify(token, now);
        if (claims == null || !mongo.exists(query(where("_id").is(claims.sid()).and("userId").is(claims.sub())
            .and("expiresAt").gt(now)), Session.class, SESSIONS)) {
            return null;
        }
        Account account = mongo.findById(claims.sub(), Account.class, USERS);
        if (account == null || !account.enabled()) {
            return null;
        }
        if (account.lastSeenAt() == null || account.lastSeenAt().isBefore(now.minus(Duration.ofHours(1)))) {
            mongo.updateFirst(query(where("_id").is(account.id()).orOperator(where("lastSeenAt").exists(false),
                where("lastSeenAt").is(null), where("lastSeenAt").lt(now.minus(Duration.ofHours(1))))),
                new Update().set("lastSeenAt", now), USERS);
        }
        return account.identity();
    }

    SessionResponse refresh(String refreshToken) {
        String oldHash = tokenHash(refreshToken);
        if (oldHash == null) {
            throw ApiException.unauthorized("Sign in again to continue.");
        }

        Instant now = Instant.now();
        String replacement = randomToken();
        Session session = mongo.findAndModify(
            query(where("tokenHash").is(oldHash).and("expiresAt").gt(now)),
            new Update().set("tokenHash", tokenHash(replacement)),
            Session.class, SESSIONS
        );
        if (session == null) {
            throw ApiException.unauthorized("Sign in again to continue.");
        }
        Account account = mongo.findById(session.userId(), Account.class, USERS);
        if (account == null || !account.enabled()) {
            mongo.remove(query(where("_id").is(session.id())), Session.class, SESSIONS);
            throw ApiException.unauthorized("Sign in again to continue.");
        }
        return response(session, account, replacement, now);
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

    List<AuthenticatedUser> members(AuthenticatedUser actor) {
        requireMemberManager(actor);
        return mongo.find(query(where("workspaceId").is(actor.workspaceId()))
            .with(Sort.by("displayName")).limit(100), Account.class, USERS)
            .stream().map(Account::identity).toList();
    }

    AuthenticatedUser addMember(AuthenticatedUser actor, String email, String password, String name, Role role) {
        requireMemberManager(actor);
        return create(UUID.randomUUID().toString(), actor.workspaceId(), email, password, name, role).identity();
    }

    AuthenticatedUser setRole(AuthenticatedUser actor, String id, Role role) {
        requireMemberManager(actor);
        if (ADMIN_ID.equals(id) || actor.id().equals(id)) {
            throw ApiException.forbidden("The primary administrator and your own account role are protected.");
        }
        var updated = mongo.findAndModify(query(where("_id").is(id).and("workspaceId").is(actor.workspaceId())),
            new Update().set("role", role), org.springframework.data.mongodb.core.FindAndModifyOptions.options().returnNew(true),
            Account.class, USERS);
        if (updated == null) {
            throw ApiException.notFound("This workspace member does not exist.");
        }
        return updated.identity();
    }

    private void requireMemberManager(AuthenticatedUser actor) {
        if (settings.publicMode()) {
            actor.requirePlatformAdmin();
        } else {
            actor.requireAdmin();
        }
    }

    Account createAccount(String email, String passwordHash, String displayName, Account.Identity identity) {
        if (passwordHash == null && identity == null) {
            throw new IllegalArgumentException("An account needs a password hash or a provider identity.");
        }
        String id = UUID.randomUUID().toString();
        String workspaceId = workspaces.createPersonal(id);
        var account = new Account(id, workspaceId, normalizeEmail(email), displayName.strip(), passwordHash, Role.ADMIN,
            true, Instant.now(), null, identity == null ? null : List.of(identity), null);
        try {
            return mongo.insert(account, USERS);
        } catch (RuntimeException error) {
            mongo.remove(query(where("_id").is(workspaceId)), "workspaces");
            if (error instanceof DuplicateKeyException) {
                throw ApiException.conflict("This account already exists.");
            }
            throw error;
        }
    }

    java.util.Optional<Account> findByIdentity(String provider, String subject) {
        return java.util.Optional.ofNullable(mongo.findOne(query(where("identities").elemMatch(
            where("provider").is(provider).and("subject").is(subject))), Account.class, USERS));
    }

    java.util.Optional<Account> findById(String userId) {
        return java.util.Optional.ofNullable(mongo.findById(userId, Account.class, USERS));
    }

    java.util.Optional<Account> findByEmail(String email) {
        return java.util.Optional.ofNullable(mongo.findOne(query(where("email").is(normalizeEmail(email))),
            Account.class, USERS));
    }

    /**
     * Attaches a provider identity to an enabled account that has no identity for that provider yet (at most one per
     * provider). Empty when the account is missing, disabled or already holds an identity for the provider. Throws
     * {@link DuplicateKeyException} when another account holds the identity.
     */
    java.util.Optional<Account> addIdentity(String userId, Account.Identity identity) {
        var target = query(where("_id").is(userId).and("enabled").is(true)
            .and("identities.provider").ne(identity.provider()));
        return java.util.Optional.ofNullable(mongo.findAndModify(target, new Update().push("identities", identity),
            org.springframework.data.mongodb.core.FindAndModifyOptions.options().returnNew(true), Account.class, USERS));
    }

    /**
     * A single-use ticket that turns the next {@code provider} callback in this browser into a link to {@code userId}.
     * Only its hash is stored; the raw value goes in the {@code datatalk_link} cookie.
     */
    String createLinkTicket(String userId, String provider) {
        String ticket = randomToken();
        mongo.insert(new LinkTicket(tokenHash(ticket), userId, provider, Instant.now().plus(LINK_TICKET_LIFETIME)),
            LINK_TICKETS);
        return ticket;
    }

    /** Redeems a link ticket at most once: the user id when it is valid, unexpired and for {@code provider}. */
    java.util.Optional<String> redeemLinkTicket(String ticket, String provider) {
        String hash = tokenHash(ticket);
        if (hash == null || provider == null) {
            return java.util.Optional.empty();
        }
        LinkTicket redeemed = mongo.findAndRemove(query(where("_id").is(hash).and("provider").is(provider)
            .and("expiresAt").gt(Instant.now())), LinkTicket.class, LINK_TICKETS);
        return java.util.Optional.ofNullable(redeemed).map(LinkTicket::userId);
    }

    /** The account's sign-in methods. */
    SignInMethods signInMethods(String userId) {
        Account account = mongo.findById(userId, Account.class, USERS);
        if (account == null) {
            throw ApiException.notFound("This account does not exist.");
        }
        return new SignInMethods(account.identitiesOrEmpty().stream()
            .map(identity -> new LinkedIdentity(identity.provider(), identity.email(), identity.linkedAt())).toList(),
            account.passwordHash() != null);
    }

    /**
     * Removes the account's {@code provider} identity, atomically refusing when it is the last way to sign in (no
     * password and no identity from another provider).
     */
    void unlinkIdentity(String userId, String provider) {
        var keepsAnotherMethod = new org.springframework.data.mongodb.core.query.Criteria().orOperator(
            where("passwordHash").type(org.springframework.data.mongodb.core.schema.JsonSchemaObject.Type.STRING),
            where("identities").elemMatch(where("provider").ne(provider)));
        var target = query(where("_id").is(userId).and("identities.provider").is(provider)
            .andOperator(keepsAnotherMethod));
        var removed = mongo.updateFirst(target, new Update().pull("identities",
            new org.bson.Document("provider", provider)), USERS);
        if (removed.getModifiedCount() > 0) {
            return;
        }
        if (mongo.exists(query(where("_id").is(userId).and("identities.provider").is(provider)), USERS)) {
            throw ApiException.conflict("Keep at least one way to sign in.");
        }
        throw ApiException.notFound("This sign-in method is not linked.");
    }

    /** Applies the password rules and returns the hash to store. */
    String hashPassword(String password) {
        if (!validPasswordSize(password) || password.length() < 12) {
            throw ApiException.badRequest("INVALID_PASSWORD", "Enter a password with at least 12 characters and at most 72 UTF-8 bytes.");
        }
        return passwords.encode(password);
    }

    private Account create(String id, String workspaceId, String email, String password, String displayName, Role role) {
        String hash = hashPassword(password);
        var account = new Account(id, workspaceId, normalizeEmail(email), displayName.strip(),
            hash, role, true, Instant.now(), ADMIN_ID.equals(id) ? Boolean.TRUE : null, null, null);
        try {
            return mongo.insert(account, USERS);
        } catch (DuplicateKeyException error) {
            throw ApiException.conflict("This account already exists or initial setup is complete.");
        }
    }

    SessionResponse openSession(Account account) {
        Instant now = Instant.now();
        String value = randomToken();
        Session session = mongo.insert(new Session(UUID.randomUUID().toString(), account.id(), tokenHash(value),
            now.plus(SESSION_DURATION)), SESSIONS);
        return response(session, account, value, now);
    }

    private SessionResponse response(Session session, Account account, String refreshToken, Instant now) {
        return new SessionResponse(tokens.issue(account.id(), session.id(), now), refreshToken,
            Duration.between(now, session.expiresAt()), account.identity());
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

    private static String tokenHash(String token) {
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

    public enum Role { ADMIN, ANALYST, VIEWER }

    private record Session(@Id String id, String userId, String tokenHash, Instant expiresAt) {}
    private record LinkTicket(@Id String id, String userId, String provider, Instant expiresAt) {}
    record LinkedIdentity(String provider, String email, Instant linkedAt) {}
    record SignInMethods(List<LinkedIdentity> identities, boolean hasPassword) {}
    record SessionResponse(String accessToken, String refreshToken, Duration cookieLifetime, AuthenticatedUser user) {}
}
