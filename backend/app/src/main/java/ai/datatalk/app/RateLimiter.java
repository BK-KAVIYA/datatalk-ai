package ai.datatalk.app;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** In-memory fixed-window limiter, keyed per bucket and client, holding at most 10 000 keys per bucket. */
@Component
class RateLimiter {
    private static final int MAX_KEYS = 10_000;
    private final Clock clock;
    private final Map<String, Map<String, Window>> buckets = new ConcurrentHashMap<>();

    @Autowired
    RateLimiter() {
        this(Clock.systemUTC());
    }

    RateLimiter(Clock clock) {
        this.clock = clock;
    }

    void check(String bucket, String clientKey, int limit, Duration window) {
        long now = clock.millis();
        long length = window.toMillis();
        Map<String, Window> keys = buckets.computeIfAbsent(bucket, name -> new ConcurrentHashMap<>());
        if (keys.size() >= MAX_KEYS) {
            keys.entrySet().removeIf(entry -> now - entry.getValue().start() >= length);
        }
        if (keys.size() >= MAX_KEYS && !keys.containsKey(clientKey)) {
            throw throttle();
        }
        Window current = keys.compute(clientKey, (key, previous) -> previous == null || now - previous.start() >= length
            ? new Window(now, 1) : new Window(previous.start(), previous.count() + 1));
        if (current.count() > limit) {
            throw throttle();
        }
    }

    private static ApiException throttle() {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "Too many attempts. Try again shortly.");
    }

    private record Window(long start, int count) {}
}
