package ai.datatalk.app;

import java.time.Instant;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** Decides what a completed provider sign-in means: sign in, link, create, or refuse with an error code. */
@Component
class OAuthAccounts {
    private static final int MAX_DISPLAY_NAME = 80;
    private static final Runnable NO_GUARD = () -> {};

    private final AuthService auth;
    private final PublicSettings settings;

    OAuthAccounts(AuthService auth, PublicSettings settings) {
        this.auth = auth;
        this.settings = settings;
    }

    /** The provider's view of the user. {@code verifiedEmail} is null unless the provider verified it. */
    record ProviderIdentity(String provider, String subject, String verifiedEmail, String displayName) {
        /**
         * From Google's OIDC claims; the email counts only when {@code email_verified} is true. Null when the
         * claims carry no {@code sub}.
         */
        static ProviderIdentity google(Map<String, Object> claims) {
            String subject = subject(claims.get("sub"));
            return subject == null ? null : new ProviderIdentity("google", subject,
                GitHubEmails.verifiedOidcEmail(claims).orElse(null), text(claims.get("name")));
        }

        /**
         * From GitHub's user attributes plus {@link GitHubEmails#VERIFIED_EMAIL}; the profile email is ignored.
         * Null when the attributes carry no {@code id}.
         */
        static ProviderIdentity github(Map<String, Object> attributes) {
            String subject = subject(attributes.get("id"));
            String name = text(attributes.get("name"));
            return subject == null ? null : new ProviderIdentity("github", subject,
                text(attributes.get(GitHubEmails.VERIFIED_EMAIL)), name != null ? name : text(attributes.get("login")));
        }

        private static String subject(Object value) {
            String subject = value == null ? null : String.valueOf(value).strip();
            return subject == null || subject.isEmpty() ? null : subject;
        }

        private static String text(Object value) {
            return value instanceof String s && !s.isBlank() ? s : null;
        }
    }

    sealed interface Outcome permits SignIn, Linked, Refused {}

    /** Sign {@code account} in. {@code created} is true when this sign-in created the account. */
    record SignIn(Account account, boolean created) implements Outcome {}

    record Linked(Account account) implements Outcome {}

    record Refused(String errorCode) implements Outcome {}

    Outcome resolve(ProviderIdentity id, String linkUserId) {
        return resolve(id, linkUserId, NO_GUARD);
    }

    /**
     * As {@link #resolve(ProviderIdentity, String)}; {@code beforeCreate} runs just before a new account would be
     * created (rule 6) and may throw to stop it, for example the sign-up rate limit.
     */
    Outcome resolve(ProviderIdentity id, String linkUserId, Runnable beforeCreate) {
        var existing = auth.findByIdentity(id.provider(), id.subject());
        String email = id.verifiedEmail() == null || id.verifiedEmail().isBlank()
            ? null : AuthService.normalizeEmail(id.verifiedEmail());

        // 1. Linking to the signed-in account (at most one identity per provider).
        if (linkUserId != null) {
            if (existing.isPresent()) {
                if (!existing.get().id().equals(linkUserId)) {
                    return new Refused("identity_in_use");
                }
                return existing.get().enabled() ? new Linked(existing.get()) : new Refused("account_disabled");
            }
            try {
                return auth.addIdentity(linkUserId, identity(id, email))
                    .<Outcome>map(Linked::new).orElseGet(() -> refusedLink(linkUserId, id.provider()));
            } catch (DuplicateKeyException taken) {
                return new Refused("identity_in_use");
            }
        }
        // 2. A known identity.
        if (existing.isPresent()) {
            return existing.get().enabled() ? new SignIn(existing.get(), false) : new Refused("account_disabled");
        }
        // 3. No registration in private mode.
        if (!settings.publicMode()) {
            return new Refused("not_registered");
        }
        // 4. An account must have a verified email.
        if (email == null) {
            return new Refused("no_verified_email");
        }
        // 5. No linking by email.
        if (auth.findByEmail(email).isPresent()) {
            return new Refused("email_in_use");
        }
        // 6. A new account in a new workspace.
        beforeCreate.run();
        try {
            return new SignIn(auth.createAccount(email, null, displayName(id, email), identity(id, email)), true);
        } catch (ApiException conflict) {
            if (conflict.status() != HttpStatus.CONFLICT) {
                throw conflict;
            }
            // Lost a race: either the same identity signed up concurrently or the email was just taken.
            return auth.findByIdentity(id.provider(), id.subject())
                .<Outcome>map(found -> found.enabled() ? new SignIn(found, false) : new Refused("account_disabled"))
                .orElse(new Refused("email_in_use"));
        }
    }

    /**
     * Why {@code addIdentity} refused: the enabled target already holds another identity for this provider (one per
     * provider) gives {@code identity_in_use}; a missing or disabled target gives {@code oauth_failed}.
     */
    private Refused refusedLink(String linkUserId, String provider) {
        boolean providerTaken = auth.findById(linkUserId).filter(Account::enabled)
            .map(account -> account.identitiesOrEmpty().stream().anyMatch(i -> provider.equals(i.provider())))
            .orElse(false);
        return new Refused(providerTaken ? "identity_in_use" : "oauth_failed");
    }

    private static Account.Identity identity(ProviderIdentity id, String email) {
        return new Account.Identity(id.provider(), id.subject(), email, Instant.now());
    }

    private static String displayName(ProviderIdentity id, String email) {
        String name = id.displayName() == null || id.displayName().isBlank()
            ? email.substring(0, email.indexOf('@') < 1 ? email.length() : email.indexOf('@'))
            : id.displayName().strip();
        return name.codePointCount(0, name.length()) <= MAX_DISPLAY_NAME
            ? name : name.substring(0, name.offsetByCodePoints(0, MAX_DISPLAY_NAME));
    }
}
