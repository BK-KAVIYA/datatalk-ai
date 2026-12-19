package ai.datatalk.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

import ai.datatalk.ai.OllamaProvider;
import ai.datatalk.mcp.DatabaseMcpClient;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest
class OAuthAccountsTest {
    @Container
    static final MongoDBContainer metadata = new MongoDBContainer("mongo:8.0");

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry properties) {
        properties.add("spring.data.mongodb.uri", () -> metadata.getReplicaSetUrl("datatalk_oauth_accounts_test"));
        properties.add("JWT_SECRET", OAuthAccountsTest::randomSecret);
        properties.add("CREDENTIAL_ENCRYPTION_KEY", OAuthAccountsTest::randomSecret);
    }

    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @Autowired
    AuthService auth;
    @Autowired
    MongoTemplate mongo;
    @MockitoBean
    DatabaseMcpClient mcp;
    @MockitoBean
    OllamaProvider ollama;

    private OAuthAccounts publicAccounts;
    private OAuthAccounts privateAccounts;

    @BeforeEach
    void setUp() {
        publicAccounts = new OAuthAccounts(auth, settings(true));
        privateAccounts = new OAuthAccounts(auth, settings(false));
    }

    @Test
    void linkAttachesIdentityToSignedInAccount() {
        Account owner = emailAccount(unique("owner") + "@example.test");
        var identity = google(unique("sub"), unique("other") + "@example.test");
        var outcome = publicAccounts.resolve(identity, owner.id());
        assertThat(outcome).isInstanceOf(OAuthAccounts.Linked.class);
        assertThat(((OAuthAccounts.Linked) outcome).account().id()).isEqualTo(owner.id());
        assertThat(auth.findByIdentity("google", identity.subject())).map(Account::id).contains(owner.id());
    }

    @Test
    void linkRefusedWhenIdentityBelongsToAnotherAccount() {
        var identity = google(unique("sub"), unique("first") + "@example.test");
        Account first = signIn(publicAccounts.resolve(identity, null));
        Account other = emailAccount(unique("second") + "@example.test");
        assertThat(publicAccounts.resolve(identity, other.id())).isEqualTo(new OAuthAccounts.Refused("identity_in_use"));
        assertThat(auth.findByIdentity("google", identity.subject())).map(Account::id).contains(first.id());
    }

    @Test
    void knownIdentitySignsIn() {
        var identity = github(unique("sub"), unique("known") + "@example.test");
        Account created = signIn(publicAccounts.resolve(identity, null));
        // Works in private mode too: an already-linked identity is not a registration.
        Account again = signIn(privateAccounts.resolve(identity, null));
        assertThat(again.id()).isEqualTo(created.id());
    }

    @Test
    void disabledAccountRefused() {
        var identity = google(unique("sub"), unique("disabled") + "@example.test");
        Account created = signIn(publicAccounts.resolve(identity, null));
        mongo.updateFirst(query(where("_id").is(created.id())), new Update().set("enabled", false), "users");
        assertThat(publicAccounts.resolve(identity, null)).isEqualTo(new OAuthAccounts.Refused("account_disabled"));
    }

    @Test
    void privateModeUnknownIdentityNotRegistered() {
        long before = users();
        var identity = google(unique("sub"), unique("private") + "@example.test");
        assertThat(privateAccounts.resolve(identity, null)).isEqualTo(new OAuthAccounts.Refused("not_registered"));
        assertThat(users()).isEqualTo(before);
    }

    @Test
    void missingVerifiedEmailRefused() {
        var identity = new OAuthAccounts.ProviderIdentity("github", unique("sub"), null, "No Email");
        assertThat(publicAccounts.resolve(identity, null)).isEqualTo(new OAuthAccounts.Refused("no_verified_email"));
    }

    @Test
    void noVerifiedEmailNeverStoresUser() {
        long before = users();
        var identity = new OAuthAccounts.ProviderIdentity("github", unique("sub"), null, "No Email");
        publicAccounts.resolve(identity, null);
        publicAccounts.resolve(new OAuthAccounts.ProviderIdentity("github", unique("sub"), "  ", "Blank"), null);
        assertThat(users()).isEqualTo(before);
        assertThat(mongo.count(query(where("email").is(null)), "users")).isZero();
    }

    @Test
    void existingEmailRefused() {
        String email = unique("taken") + "@example.test";
        emailAccount(email);
        assertThat(publicAccounts.resolve(google(unique("sub"), email), null))
            .isEqualTo(new OAuthAccounts.Refused("email_in_use"));
    }

    @Test
    void emailCollisionIsCaseInsensitive() {
        String local = unique("alice");
        emailAccount(local + "@example.com");
        long before = users();
        var identity = google(unique("sub"), local.toUpperCase(java.util.Locale.ROOT).charAt(0) + local.substring(1)
            + "@Example.COM");
        assertThat(publicAccounts.resolve(identity, null)).isEqualTo(new OAuthAccounts.Refused("email_in_use"));
        assertThat(users()).isEqualTo(before);
    }

    @Test
    void newIdentityCreatesAccountInNewWorkspace() {
        String email = unique("new") + "@Example.test";
        var identity = github(unique("sub"), email);
        var outcome = publicAccounts.resolve(identity, null);
        assertThat(outcome).isInstanceOf(OAuthAccounts.SignIn.class);
        assertThat(((OAuthAccounts.SignIn) outcome).created()).isTrue();
        Account account = ((OAuthAccounts.SignIn) outcome).account();
        assertThat(account.email()).isEqualTo(email.toLowerCase(java.util.Locale.ROOT));
        assertThat(account.workspaceId()).startsWith("ws_");
        assertThat(account.role()).isEqualTo(AuthService.Role.ADMIN);
        assertThat(account.passwordHash()).isNull();
        assertThat(account.identitiesOrEmpty()).singleElement()
            .satisfies(linked -> {
                assertThat(linked.provider()).isEqualTo("github");
                assertThat(linked.subject()).isEqualTo(identity.subject());
            });
    }

    @Test
    void displayNameFallsBackToEmailLocalPart() {
        String local = unique("nameless");
        var identity = new OAuthAccounts.ProviderIdentity("google", unique("sub"), local + "@example.test", " ");
        assertThat(signIn(publicAccounts.resolve(identity, null)).displayName()).isEqualTo(local);
    }

    @Test
    void identityReusedAfterSignInReturnsSameAccount() {
        var identity = google(unique("sub"), unique("reuse") + "@example.test");
        var first = publicAccounts.resolve(identity, null);
        var second = publicAccounts.resolve(identity, null);
        assertThat(((OAuthAccounts.SignIn) first).created()).isTrue();
        assertThat(((OAuthAccounts.SignIn) second).created()).isFalse();
        assertThat(((OAuthAccounts.SignIn) second).account().id()).isEqualTo(((OAuthAccounts.SignIn) first).account().id());
    }

    @Test
    void creationRunsGuardFirst() {
        long before = users();
        var identity = google(unique("sub"), unique("guarded") + "@example.test");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> publicAccounts.resolve(identity, null, () -> {
            throw new IllegalStateException("limited");
        })).hasMessage("limited");
        assertThat(users()).isEqualTo(before);
    }

    @Test
    void googleIdentityFromOidcClaims() {
        var verified = OAuthAccounts.ProviderIdentity.google(Map.of("sub", "g-1", "email", "A@x.com",
            "email_verified", true, "name", "Ann"));
        assertThat(verified).isEqualTo(new OAuthAccounts.ProviderIdentity("google", "g-1", "A@x.com", "Ann"));
        var unverified = OAuthAccounts.ProviderIdentity.google(Map.of("sub", "g-2", "email", "b@x.com",
            "email_verified", false));
        assertThat(unverified.verifiedEmail()).isNull();
    }

    @Test
    void githubIdentityFromAttributes() {
        var identity = OAuthAccounts.ProviderIdentity.github(Map.of("id", 42, "login", "octo",
            GitHubEmails.VERIFIED_EMAIL, "o@x.com"));
        assertThat(identity).isEqualTo(new OAuthAccounts.ProviderIdentity("github", "42", "o@x.com", "octo"));
        var unverified = OAuthAccounts.ProviderIdentity.github(Map.of("id", 43, "login", "x", "email", "x@x.com"));
        assertThat(unverified.verifiedEmail()).isNull();
    }

    @Test
    void missingProviderSubjectGivesNoIdentity() {
        assertThat(OAuthAccounts.ProviderIdentity.github(Map.of("login", "octo",
            GitHubEmails.VERIFIED_EMAIL, "o@x.com"))).isNull();
        assertThat(OAuthAccounts.ProviderIdentity.github(Map.of("id", " ", "login", "octo"))).isNull();
        assertThat(OAuthAccounts.ProviderIdentity.google(Map.of("email", "a@x.com", "email_verified", true))).isNull();
        assertThat(OAuthAccounts.ProviderIdentity.google(Map.of("sub", "", "email", "a@x.com"))).isNull();
    }

    @Test
    void linkToDisabledAccountAlreadyHoldingIdentityRefused() {
        var identity = google(unique("sub"), unique("relink") + "@example.test");
        Account owner = signIn(publicAccounts.resolve(identity, null));
        mongo.updateFirst(query(where("_id").is(owner.id())), new Update().set("enabled", false), "users");
        assertThat(publicAccounts.resolve(identity, owner.id())).isEqualTo(new OAuthAccounts.Refused("account_disabled"));
    }

    @Test
    void secondIdentitySameProviderRefused() {
        Account owner = emailAccount(unique("one-per") + "@example.test");
        var first = github(unique("sub"), unique("first") + "@example.test");
        assertThat(publicAccounts.resolve(first, owner.id())).isInstanceOf(OAuthAccounts.Linked.class);
        var second = github(unique("sub"), unique("second") + "@example.test");
        assertThat(publicAccounts.resolve(second, owner.id())).isEqualTo(new OAuthAccounts.Refused("identity_in_use"));
        assertThat(auth.findByIdentity("github", second.subject())).isEmpty();
        // The store itself refuses a second identity for the provider, so a race cannot add one either.
        assertThat(auth.addIdentity(owner.id(), new Account.Identity("github", second.subject(), null,
            java.time.Instant.now()))).isEmpty();
        // Relinking the same identity is still a no-op success, and another provider can still be linked.
        assertThat(publicAccounts.resolve(first, owner.id())).isInstanceOf(OAuthAccounts.Linked.class);
        assertThat(publicAccounts.resolve(google(unique("sub"), null), owner.id())).isInstanceOf(OAuthAccounts.Linked.class);
        assertThat(mongo.findById(owner.id(), Account.class, "users").identitiesOrEmpty()).hasSize(2);
    }

    private Account signIn(OAuthAccounts.Outcome outcome) {
        assertThat(outcome).isInstanceOf(OAuthAccounts.SignIn.class);
        return ((OAuthAccounts.SignIn) outcome).account();
    }

    private Account emailAccount(String email) {
        return auth.createAccount(email, auth.hashPassword("a-long-enough-password"), "Email User", null);
    }

    private long users() {
        return mongo.getCollection("users").countDocuments();
    }

    private static OAuthAccounts.ProviderIdentity google(String subject, String email) {
        return new OAuthAccounts.ProviderIdentity("google", subject, email, "Google User");
    }

    private static OAuthAccounts.ProviderIdentity github(String subject, String email) {
        return new OAuthAccounts.ProviderIdentity("github", subject, email, "GitHub User");
    }

    private static String unique(String prefix) {
        return prefix + SEQUENCE.incrementAndGet() + UUID.randomUUID().toString().substring(0, 8);
    }

    private static PublicSettings settings(boolean publicMode) {
        return new PublicSettings(publicMode, "", "", "", "", "", "", "", 50, 1, 0);
    }

    private static String randomSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
