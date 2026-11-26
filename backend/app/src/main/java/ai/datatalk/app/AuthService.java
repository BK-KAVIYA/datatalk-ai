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
    private static final String ADMIN_ID = "initial-administrator";
    private static final String DEFAULT_WORKSPACE = "default-workspace";
    private static final Duration SESSION_DURATION = Duration.ofDays(7);
    private final SecureRandom secureRandom = new SecureRandom();
    private final PasswordEncoder passwords;
    private final MongoTemplate mongo;
    private final AccessTokens tokens;
    private final String setupToken;
    private final String dummyPasswordHash;

    AuthService(MongoTemplate mongo, PasswordEncoder passwords, AccessTokens tokens,
                @Value("${INITIAL_ADMIN_SETUP_TOKEN:}") String setupToken) {
        this.mongo = mongo;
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
        return open(account);
    }

    SessionResponse login(String email, String password) {
        Account account = mongo.findOne(query(where("email").is(normalizeEmail(email))), Account.class, USERS);
        boolean matches = validPasswordSize(password)
            && passwords.matches(password, account == null ? dummyPasswordHash : account.passwordHash());
        if (!matches || account == null || !account.enabled()) {
            throw ApiException.unauthorized("The email or password is incorrect.");
        }
        return open(account);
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
        actor.requireAdmin();
        return mongo.find(query(where("workspaceId").is(actor.workspaceId()))
            .with(Sort.by("displayName")).limit(100), Account.class, USERS)
            .stream().map(Account::identity).toList();
    }

    AuthenticatedUser addMember(AuthenticatedUser actor, String email, String password, String name, Role role) {
        actor.requireAdmin();
        return create(UUID.randomUUID().toString(), actor.workspaceId(), email, password, name, role).identity();
    }

    AuthenticatedUser setRole(AuthenticatedUser actor, String id, Role role) {
        actor.requireAdmin();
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

    private Account create(String id, String workspaceId, String email, String password, String displayName, Role role) {
        if (!validPasswordSize(password) || password.length() < 12) {
            throw ApiException.badRequest("INVALID_PASSWORD", "Enter a password with at least 12 characters and at most 72 UTF-8 bytes.");
        }
        var account = new Account(id, workspaceId, normalizeEmail(email), displayName.strip(),
            passwords.encode(password), role, true, Instant.now());
        try {
            return mongo.insert(account, USERS);
        } catch (DuplicateKeyException error) {
            throw ApiException.conflict("This account already exists or initial setup is complete.");
        }
    }

    private SessionResponse open(Account account) {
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

    private static String normalizeEmail(String email) {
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

    private record Account(@Id String id, String workspaceId, String email, String displayName,
                           String passwordHash, Role role, boolean enabled, Instant createdAt) {
        AuthenticatedUser identity() {
            return new AuthenticatedUser(id, workspaceId, email, displayName, role.name());
        }
    }

    private record Session(@Id String id, String userId, String tokenHash, Instant expiresAt) {}
    record SessionResponse(String accessToken, String refreshToken, Duration cookieLifetime, AuthenticatedUser user) {}
}
