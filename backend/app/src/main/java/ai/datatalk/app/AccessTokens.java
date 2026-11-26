package ai.datatalk.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class AccessTokens {
    private static final String HEADER = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9";
    private static final String ISSUER = "datatalk-ai";
    private static final long ACCESS_SECONDS = 900;
    private final ObjectMapper mapper;
    private final SecretKeySpec key;

    AccessTokens(ObjectMapper mapper, @Value("${JWT_SECRET:}") String secret) {
        this.mapper = mapper;
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(secret);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("JWT_SECRET must be a Base64-encoded key.", error);
        }
        if (bytes.length < 32) {
            throw new IllegalArgumentException("JWT_SECRET must contain at least 32 bytes.");
        }
        key = new SecretKeySpec(bytes, "HmacSHA256");
    }

    String issue(String subject, String sessionId, Instant now) {
        var claims = new Claims(ISSUER, subject, sessionId, now.getEpochSecond(), now.plusSeconds(ACCESS_SECONDS).getEpochSecond());
        try {
            String payload = HEADER + "." + encode(mapper.writeValueAsBytes(claims));
            return payload + "." + encode(sign(payload));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Unable to encode access token", error);
        }
    }

    Claims verify(String token, Instant now) {
        if (token.length() > 4096) {
            return null;
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || !HEADER.equals(parts[0])) {
            return null;
        }
        try {
            var decoder = Base64.getUrlDecoder();
            byte[] expected = sign(parts[0] + "." + parts[1]);
            if (!MessageDigest.isEqual(expected, decoder.decode(parts[2]))) {
                return null;
            }
            var claims = mapper.readValue(decoder.decode(parts[1]), Claims.class);
            long second = now.getEpochSecond();
            if (!ISSUER.equals(claims.iss()) || claims.sub() == null || claims.sid() == null
                || claims.iat() > second || claims.exp() <= second || claims.exp() - claims.iat() != ACCESS_SECONDS) {
                return null;
            }
            return claims;
        } catch (java.io.IOException | IllegalArgumentException error) {
            return null;
        }
    }

    private byte[] sign(String input) {
        try {
            Mac mac = Mac.getInstance(key.getAlgorithm());
            mac.init(key);
            return mac.doFinal(input.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("HMAC-SHA256 is unavailable", error);
        }
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    record Claims(String iss, String sub, String sid, long iat, long exp) {}
}
