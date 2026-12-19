package ai.datatalk.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RateLimiterTest {
    private static final Duration MINUTE = Duration.ofMinutes(1);

    @Test
    void allowsUpToLimitThenThrows() {
        var limiter = new RateLimiter();
        for (int i = 0; i < 3; i++) {
            limiter.check("login", "1.2.3.4", 3, MINUTE);
        }
        assertThatThrownBy(() -> limiter.check("login", "1.2.3.4", 3, MINUTE))
            .isInstanceOfSatisfying(ApiException.class, e -> {
                assertThat(e.code()).isEqualTo("RATE_LIMITED");
                assertThat(e.status().value()).isEqualTo(429);
                assertThat(e.getMessage()).isEqualTo("Too many attempts. Try again shortly.");
            });
    }

    @Test
    void bucketsAndKeysAreIndependent() {
        var limiter = new RateLimiter();
        limiter.check("a", "k1", 1, MINUTE);
        assertThatCode(() -> limiter.check("b", "k1", 1, MINUTE)).doesNotThrowAnyException();
        assertThatCode(() -> limiter.check("a", "k2", 1, MINUTE)).doesNotThrowAnyException();
        assertThatThrownBy(() -> limiter.check("a", "k1", 1, MINUTE)).isInstanceOf(ApiException.class);
    }

    @Test
    void windowResets() {
        var clock = new MutableClock();
        var limiter = new RateLimiter(clock);
        limiter.check("a", "k", 1, MINUTE);
        assertThatThrownBy(() -> limiter.check("a", "k", 1, MINUTE)).isInstanceOf(ApiException.class);
        clock.now = clock.now.plus(MINUTE).plusSeconds(1);
        assertThatCode(() -> limiter.check("a", "k", 1, MINUTE)).doesNotThrowAnyException();
    }

    private static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");

        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
