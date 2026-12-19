package ai.datatalk.app;

import java.util.ArrayList;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.security.config.oauth2.client.CommonOAuth2Provider;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;

/** Builds the OAuth client registrations in code, and only when at least one provider has credentials. */
@Configuration
class OAuthClients {
    static final String CALLBACK_PATH = "/api/v1/auth/oauth2/callback/{registrationId}";

    @Bean
    @Conditional(AnyProviderConfigured.class)
    ClientRegistrationRepository clientRegistrationRepository(PublicSettings settings) {
        List<ClientRegistration> registrations = new ArrayList<>();
        String redirect = settings.baseUrl() + CALLBACK_PATH;
        if (settings.providers().contains("google")) {
            registrations.add(CommonOAuth2Provider.GOOGLE.getBuilder("google")
                .clientId(settings.clientId("google")).clientSecret(settings.clientSecret("google"))
                .redirectUri(redirect).scope("openid", "email", "profile").build());
        }
        if (settings.providers().contains("github")) {
            registrations.add(CommonOAuth2Provider.GITHUB.getBuilder("github")
                .clientId(settings.clientId("github")).clientSecret(settings.clientSecret("github"))
                .redirectUri(redirect).scope("read:user", "user:email").build());
        }
        return new InMemoryClientRegistrationRepository(registrations);
    }

    /** Mirrors {@link PublicSettings}: a provider counts only when both its id and secret are non-blank. */
    static class AnyProviderConfigured implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return configured(context, "GOOGLE") || configured(context, "GITHUB");
        }

        private static boolean configured(ConditionContext context, String prefix) {
            var env = context.getEnvironment();
            return hasText(env.getProperty(prefix + "_CLIENT_ID")) && hasText(env.getProperty(prefix + "_CLIENT_SECRET"));
        }

        private static boolean hasText(String value) {
            return value != null && !value.isBlank();
        }
    }
}
