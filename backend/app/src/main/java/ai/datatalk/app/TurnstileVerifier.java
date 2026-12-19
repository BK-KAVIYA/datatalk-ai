package ai.datatalk.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Verifies a Cloudflare Turnstile token. Any failure to get a clear "success" answer counts as a failed check. */
@Component
class TurnstileVerifier {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final URI url;
    private final String secret;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();

    TurnstileVerifier(@Value("${TURNSTILE_VERIFY_URL:https://challenges.cloudflare.com/turnstile/v0/siteverify}") String url,
                      @Value("${TURNSTILE_SECRET_KEY:}") String secret) {
        this.url = URI.create(url);
        this.secret = secret;
    }

    boolean verify(String token, String remoteIp) {
        if (token == null || token.isBlank() || secret == null || secret.isBlank()) {
            return false;
        }
        try {
            var form = new StringBuilder("secret=").append(encode(secret)).append("&response=").append(encode(token));
            if (remoteIp != null && !remoteIp.isBlank()) {
                form.append("&remoteip=").append(encode(remoteIp));
            }
            var request = HttpRequest.newBuilder(url).timeout(TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form.toString())).build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 && JSON.readTree(response.body()).path("success").asBoolean(false);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception failure) {
            return false;
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
