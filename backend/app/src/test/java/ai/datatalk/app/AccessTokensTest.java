package ai.datatalk.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class AccessTokensTest {
    private final AccessTokens tokens = new AccessTokens(new ObjectMapper(), Base64.getEncoder().encodeToString(new byte[32]));
    private final Instant now = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void signedTokenContainsBoundUserAndSessionUntilExpiry() {
        String token = tokens.issue("user-a", "session-a", now);
        assertThat(tokens.verify(token, now.plusSeconds(899))).isEqualTo(
            new AccessTokens.Claims("datatalk-ai", "user-a", "session-a", now.getEpochSecond(), now.getEpochSecond() + 900));
        assertThat(tokens.verify(token, now.plusSeconds(900))).isNull();
        assertThat(tokens.verify(token, now.minusSeconds(1))).isNull();
    }

    @Test
    void rejectsChangedPayloadAndWrongSigningKey() {
        String token = tokens.issue("user-a", "session-a", now);
        int offset = token.indexOf('.') + 1;
        char changed = token.charAt(offset) == 'A' ? 'B' : 'A';
        assertThat(tokens.verify(token.substring(0, offset) + changed + token.substring(offset + 1), now)).isNull();
        byte[] otherKey = new byte[32];
        otherKey[0] = 1;
        var other = new AccessTokens(new ObjectMapper(), Base64.getEncoder().encodeToString(otherKey));
        assertThat(other.verify(token, now)).isNull();
    }
}
