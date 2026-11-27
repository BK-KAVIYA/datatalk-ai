package ai.datatalk.app;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Service;

/**
 * Google sign-in with the OpenID Connect authorization code flow, PKCE, state and nonce.
 * Optional: it is enabled only when GOOGLE_CLIENT_ID, GOOGLE_CLIENT_SECRET and APP_PUBLIC_URL are configured.
 */
@Service
class GoogleSignIn {
    static final String STATE_COOKIE = "datatalk_oauth";
    private static final Logger log = LoggerFactory.getLogger(GoogleSignIn.class);
    private static final String STATES = "oauthStates";
    private static final Duration STATE_LIFETIME = Duration.ofMinutes(10);
    private static final Set<String> ISSUERS = Set.of("https://accounts.google.com", "accounts.google.com");
    private final SecureRandom random = new SecureRandom();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    private final MongoTemplate mongo;
    private final ObjectMapper mapper;
    private final String clientId;
    private final String clientSecret;
    private final String redirectUri;
    private final String authorizationUri;
    private final String tokenUri;
    private final Set<String> issuers;
    private final JwtDecoder decoder;

    GoogleSignIn(MongoTemplate mongo, ObjectMapper mapper,
                 @Value("${GOOGLE_CLIENT_ID:}") String clientId, @Value("${GOOGLE_CLIENT_SECRET:}") String clientSecret,
                 @Value("${APP_PUBLIC_URL:}") String publicUrl,
                 @Value("${GOOGLE_AUTHORIZATION_URI:https://accounts.google.com/o/oauth2/v2/auth}") String authorizationUri,
                 @Value("${GOOGLE_TOKEN_URI:https://oauth2.googleapis.com/token}") String tokenUri,
                 @Value("${GOOGLE_JWK_SET_URI:https://www.googleapis.com/oauth2/v3/certs}") String jwkSetUri,
                 @Value("${GOOGLE_ISSUER:}") String issuerOverride) {
        this.mongo = mongo;
        this.mapper = mapper;
        this.clientId = clientId.strip();
        this.clientSecret = clientSecret.strip();
        this.redirectUri = publicUrl.replaceAll("/+$", "") + "/api/v1/auth/google/callback";
        this.authorizationUri = authorizationUri;
        this.tokenUri = tokenUri;
        this.issuers = issuerOverride.isBlank() ? ISSUERS : Set.of(issuerOverride);
        boolean enabled = !this.clientId.isEmpty() && !this.clientSecret.isEmpty() && !publicUrl.isBlank();
        if (enabled) {
            NimbusJwtDecoder nimbus = NimbusJwtDecoder.withJwkSetUri(jwkSetUri).jwsAlgorithm(SignatureAlgorithm.RS256).build();
            nimbus.setJwtValidator(new JwtTimestampValidator(Duration.ofSeconds(60)));
            decoder = nimbus;
        } else {
            decoder = null;
            if (!this.clientId.isEmpty()) {
                log.warn("Google sign-in is disabled: GOOGLE_CLIENT_SECRET and APP_PUBLIC_URL are also required.");
            }
        }
    }

    boolean enabled() {
        return decoder != null;
    }

    /** Creates a single-use state bound to this browser and returns the Google authorization URL. */
    Start start(boolean remember) {
        requireEnabled();
        String state = token();
        String verifier = token();
        String nonce = token();
        Instant now = Instant.now();
        mongo.insert(new PendingState(hash(state), verifier, nonce, remember, now.plus(STATE_LIFETIME)), STATES);
        var parameters = new LinkedHashMap<String, String>();
        parameters.put("client_id", clientId);
        parameters.put("redirect_uri", redirectUri);
        parameters.put("response_type", "code");
        parameters.put("scope", "openid email profile");
        parameters.put("state", state);
        parameters.put("nonce", nonce);
        parameters.put("code_challenge", challenge(verifier));
        parameters.put("code_challenge_method", "S256");
        parameters.put("prompt", "select_account");
        return new Start(URI.create(authorizationUri + "?" + form(parameters)), state, STATE_LIFETIME);
    }

    /** Validates the callback and returns the verified Google identity. */
    Identity complete(String state, String cookieState, String code) {
        requireEnabled();
        if (state == null || cookieState == null || code == null || code.length() > 2048
            || !MessageDigest.isEqual(state.getBytes(StandardCharsets.UTF_8), cookieState.getBytes(StandardCharsets.UTF_8))) {
            throw failed("state");
        }
        PendingState pending = mongo.findAndRemove(query(where("_id").is(hash(state)).and("expiresAt").gt(Instant.now())),
            PendingState.class, STATES);
        if (pending == null) {
            throw failed("expired state");
        }
        JsonNode body = exchange(code, pending.codeVerifier());
        Jwt jwt;
        try {
            jwt = decoder.decode(body.path("id_token").asText(""));
        } catch (JwtException invalid) {
            throw failed("id token: " + invalid.getMessage());
        }
        String issuer = jwt.getClaimAsString("iss");
        if (!issuers.contains(issuer) || jwt.getAudience() == null || !jwt.getAudience().contains(clientId)
            || !pending.nonce().equals(jwt.getClaimAsString("nonce"))) {
            throw failed("claims");
        }
        String azp = jwt.getClaimAsString("azp");
        if (azp != null && !azp.equals(clientId)) {
            throw failed("authorized party");
        }
        Object verified = jwt.getClaims().get("email_verified");
        String email = jwt.getClaimAsString("email");
        if (email == null || !(Boolean.TRUE.equals(verified) || "true".equals(verified)) || email.length() > 254) {
            throw new ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "GOOGLE_EMAIL_UNVERIFIED",
                "Your Google account email address is not verified.");
        }
        return new Identity(jwt.getSubject(), email, jwt.getClaimAsString("name"), pending.remember());
    }

    private JsonNode exchange(String code, String verifier) {
        var parameters = new LinkedHashMap<String, String>();
        parameters.put("grant_type", "authorization_code");
        parameters.put("code", code);
        parameters.put("redirect_uri", redirectUri);
        parameters.put("client_id", clientId);
        parameters.put("client_secret", clientSecret);
        parameters.put("code_verifier", verifier);
        HttpRequest request = HttpRequest.newBuilder(URI.create(tokenUri)).timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(form(parameters))).build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw failed("token endpoint status " + response.statusCode());
            }
            return mapper.readTree(response.body());
        } catch (IOException failure) {
            throw failed("token endpoint " + failure.getClass().getSimpleName());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw failed("interrupted");
        }
    }

    private void requireEnabled() {
        if (!enabled()) {
            throw ApiException.unavailable("GOOGLE_SIGN_IN_DISABLED", "Google sign-in is not configured on this instance.");
        }
    }

    private static ApiException failed(String reason) {
        log.warn("Google sign-in rejected reason={}", reason);
        return ApiException.unauthorized("Google sign-in could not be completed. Try again.");
    }

    private String token() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String challenge(String verifier) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(verifier));
    }

    private static String hash(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(value));
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    private static String form(Map<String, String> parameters) {
        return parameters.entrySet().stream()
            .map(entry -> URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8) + "="
                + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
            .collect(Collectors.joining("&"));
    }

    private record PendingState(@Id String id, String codeVerifier, String nonce, boolean remember, Instant expiresAt) {}

    record Start(URI location, String state, Duration lifetime) {}

    record Identity(String subject, String email, String name, boolean remember) {}
}
