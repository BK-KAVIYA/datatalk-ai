package ai.datatalk.app;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2User;

/** Verified-email helpers for the two providers. */
final class GitHubEmails {
    static final String VERIFIED_EMAIL = "verified_email";
    private static final String EMAILS_URL = "https://api.github.com/user/emails";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final ObjectMapper JSON = new ObjectMapper();

    private GitHubEmails() {}

    /** The primary address, only if GitHub has verified it. A verified non-primary address does not count. */
    static Optional<String> primaryVerified(List<Map<String, Object>> emails) {
        if (emails == null) {
            return Optional.empty();
        }
        return emails.stream()
            .filter(e -> Boolean.TRUE.equals(e.get("primary")) && Boolean.TRUE.equals(e.get("verified")))
            .map(e -> e.get("email"))
            .filter(e -> e instanceof String s && !s.isBlank())
            .map(e -> (String) e)
            .findFirst();
    }

    /** The OIDC {@code email} claim, only when {@code email_verified} is the boolean true. */
    static Optional<String> verifiedOidcEmail(Map<String, Object> claims) {
        if (claims == null || !Boolean.TRUE.equals(claims.get("email_verified"))) {
            return Optional.empty();
        }
        return claims.get("email") instanceof String email && !email.isBlank() ? Optional.of(email) : Optional.empty();
    }

    /** Wraps the default user service; for {@code github} it adds attribute {@code verified_email} when one exists. */
    static OAuth2UserService<OAuth2UserRequest, OAuth2User> userService() {
        DefaultOAuth2UserService delegate = new DefaultOAuth2UserService();
        HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
        return userRequest -> {
            OAuth2User user = delegate.loadUser(userRequest);
            if (!"github".equals(userRequest.getClientRegistration().getRegistrationId())) {
                return user;
            }
            Map<String, Object> attributes = new HashMap<>(user.getAttributes());
            String url = emailsUrl(userRequest.getClientRegistration().getProviderDetails().getUserInfoEndpoint().getUri());
            fetch(client, url, userRequest.getAccessToken().getTokenValue()).flatMap(GitHubEmails::primaryVerified)
                .ifPresent(email -> attributes.put(VERIFIED_EMAIL, email));
            String nameAttribute = userRequest.getClientRegistration().getProviderDetails()
                .getUserInfoEndpoint().getUserNameAttributeName();
            return new DefaultOAuth2User(user.getAuthorities(), attributes, nameAttribute);
        };
    }

    /** The emails endpoint beside the registration's user-info endpoint ({@code .../user} becomes {@code .../user/emails}). */
    static String emailsUrl(String userInfoUri) {
        return userInfoUri != null && userInfoUri.endsWith("/user") ? userInfoUri + "/emails" : EMAILS_URL;
    }

    private static Optional<List<Map<String, Object>>> fetch(HttpClient client, String url, String token) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(TIMEOUT)
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/vnd.github+json").GET().build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return Optional.empty();
            }
            return Optional.of(JSON.readValue(response.body(), new TypeReference<List<Map<String, Object>>>() {}));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception error) {
            return Optional.empty();
        }
    }
}
