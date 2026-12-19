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
        if (!googleId.isBlank() && !googleSecret.isBlank()) {
            providers.add("google");
        }
        if (!githubId.isBlank() && !githubSecret.isBlank()) {
            providers.add("github");
        }
        this.turnstileSiteKey = turnstileSiteKey.isBlank() ? null : turnstileSiteKey.strip();
        this.turnstileConfigured = this.turnstileSiteKey != null && !turnstileSecretKey.isBlank();
        this.dailyQuestions = dailyQuestions;
        this.maxInFlight = maxInFlight;
        this.globalDailyQuestions = globalDailyQuestions;
    }

    boolean publicMode() { return publicMode; }
    String baseUrl() { return baseUrl; }
    Set<String> providers() { return Set.copyOf(providers); }
    String turnstileSiteKey() { return turnstileSiteKey; }
    boolean turnstileConfigured() { return turnstileConfigured; }
    int dailyQuestions() { return dailyQuestions; }
    int maxInFlight() { return maxInFlight; }
    int globalDailyQuestions() { return globalDailyQuestions; }
}
