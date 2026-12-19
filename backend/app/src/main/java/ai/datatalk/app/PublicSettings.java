package ai.datatalk.app;

import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class PublicSettings {
    private final boolean publicMode;
    private final String baseUrl;
    private final Set<String> providers = new LinkedHashSet<>();
    private final java.util.Map<String, String[]> credentials = new java.util.HashMap<>();
    private final String turnstileSiteKey;
    private final boolean turnstileConfigured;
    private final int dailyQuestions;
    private final int maxInFlight;
    private final int globalDailyQuestions;

    PublicSettings(@Value("${PUBLIC_SIGNUP_ENABLED:false}") boolean publicMode,
                   @Value("${PUBLIC_BASE_URL:}") String baseUrl,
                   @Value("${GOOGLE_CLIENT_ID:}") String googleId,
                   @Value("${GOOGLE_CLIENT_SECRET:}") String googleSecret,
                   @Value("${GITHUB_CLIENT_ID:}") String githubId,
                   @Value("${GITHUB_CLIENT_SECRET:}") String githubSecret,
                   @Value("${TURNSTILE_SITE_KEY:}") String turnstileSiteKey,
                   @Value("${TURNSTILE_SECRET_KEY:}") String turnstileSecretKey,
                   @Value("${QUOTA_DAILY_QUESTIONS:50}") int dailyQuestions,
                   @Value("${QUOTA_MAX_IN_FLIGHT:1}") int maxInFlight,
                   @Value("${QUOTA_GLOBAL_DAILY_QUESTIONS:0}") int globalDailyQuestions) {
        this.publicMode = publicMode;
        this.baseUrl = baseUrl.strip();
        if (providerConfigured(googleId, googleSecret)) {
            providers.add("google");
            credentials.put("google", new String[] {googleId.strip(), googleSecret.strip()});
        }
        if (providerConfigured(githubId, githubSecret)) {
            providers.add("github");
            credentials.put("github", new String[] {githubId.strip(), githubSecret.strip()});
        }
        this.turnstileSiteKey = turnstileSiteKey.isBlank() ? null : turnstileSiteKey.strip();
        this.turnstileConfigured = this.turnstileSiteKey != null && !turnstileSecretKey.isBlank();
        this.dailyQuestions = dailyQuestions;
        this.maxInFlight = maxInFlight;
        this.globalDailyQuestions = globalDailyQuestions;
    }

    /** The one rule for whether a provider is on: both its client id and secret are non-blank. */
    static boolean providerConfigured(String clientId, String clientSecret) {
        return clientId != null && !clientId.isBlank() && clientSecret != null && !clientSecret.isBlank();
    }

    boolean publicMode() { return publicMode; }
    String baseUrl() { return baseUrl; }
    Set<String> providers() { return Set.copyOf(providers); }
    String clientId(String provider) { return credentials.get(provider)[0]; }
    String clientSecret(String provider) { return credentials.get(provider)[1]; }
    String turnstileSiteKey() { return turnstileSiteKey; }
    boolean turnstileConfigured() { return turnstileConfigured; }
    int dailyQuestions() { return dailyQuestions; }
    int maxInFlight() { return maxInFlight; }
    int globalDailyQuestions() { return globalDailyQuestions; }
}
