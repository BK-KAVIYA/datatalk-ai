package ai.datatalk.app;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@Testcontainers(disabledWithoutDocker = true)
class UsageServiceTest {
    @Container
    static final MongoDBContainer mongoContainer = new MongoDBContainer("mongo:8.0");

    private static final AuthenticatedUser ALICE = user("alice", false);
    private static final AuthenticatedUser BOB = user("bob", false);
    private static final AuthenticatedUser ROOT = user("root", true);

    private MongoTemplate mongo;
    private WorkspaceStore store;
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-19T10:00:00Z"));

    @BeforeEach
    void setUp() {
        mongo = new MongoTemplate(new SimpleMongoClientDatabaseFactory(mongoContainer.getReplicaSetUrl("usage_test")));
        mongo.dropCollection("usage");
        store = mock(WorkspaceStore.class);
    }

    private UsageService service(boolean publicMode, int daily, int inFlight, int global, int slots) {
        var settings = new PublicSettings(publicMode, "", "", "", "", "", "", "", daily, inFlight, global);
        return new UsageService(mongo, settings, store, clock, slots);
    }

    @Test
    void countsUpToDailyLimitThenRejects() {
        var usage = service(true, 3, 1, 0, 6);
        for (int i = 0; i < 3; i++) {
            usage.acquire(ALICE, 1).close();
        }
        assertThatThrownBy(() -> usage.acquire(ALICE, 1)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo("QUOTA_EXCEEDED");
            assertThat(e.status().value()).isEqualTo(429);
            assertThat(e.getMessage()).isEqualTo("You've used today's 3 questions. The limit resets at 00:00 UTC.");
        });
        assertThat(usage.today(ALICE)).isEqualTo(new UsageService.Usage(3, 3));
        verify(store).audit(ALICE, "QUOTA_EXCEEDED", null, false, 0);
    }

    @Test
    void costCountsFully() {
        var usage = service(true, 50, 1, 0, 6);
        for (int i = 0; i < 7; i++) {
            usage.acquire(ALICE, 7).close();
        }
        assertThatThrownBy(() -> usage.acquire(ALICE, 7)).isInstanceOfSatisfying(ApiException.class,
            e -> assertThat(e.code()).isEqualTo("QUOTA_EXCEEDED"));
        assertThat(usage.today(ALICE).questionsToday()).isEqualTo(49);
        usage.acquire(ALICE, 1).close();
        assertThat(usage.today(ALICE).questionsToday()).isEqualTo(50);
    }

    @Test
    void secondConcurrentRequestRejected() {
        var usage = service(true, 50, 1, 0, 6);
        try (var first = usage.acquire(ALICE, 1)) {
            assertThatThrownBy(() -> usage.acquire(ALICE, 1)).isInstanceOfSatisfying(ApiException.class, e -> {
                assertThat(e.code()).isEqualTo("REQUEST_IN_PROGRESS");
                assertThat(e.status().value()).isEqualTo(429);
                assertThat(e.getMessage()).isEqualTo("You already have a question running.");
            });
            usage.acquire(BOB, 1).close();
        }
        assertThat(usage.today(ALICE).questionsToday()).isEqualTo(1);
    }

    @Test
    void closeReleasesInFlightAndIsIdempotent() {
        var usage = service(true, 50, 1, 0, 1);
        var first = usage.acquire(ALICE, 1);
        first.close();
        var second = usage.acquire(ALICE, 1);
        first.close();
        first.close();
        // the stale permit's repeated close must not free the second permit's slots
        assertThatThrownBy(() -> usage.acquire(ALICE, 1)).isInstanceOfSatisfying(ApiException.class,
            e -> assertThat(e.code()).isEqualTo("ANALYTICS_BUSY"));
        second.close();
        usage.acquire(ALICE, 1).close();
    }

    @Test
    void failureAfterSlotReleasesIt() {
        var usage = service(true, 1, 1, 0, 1);
        assertThatThrownBy(() -> usage.acquire(ALICE, 2)).isInstanceOfSatisfying(ApiException.class,
            e -> assertThat(e.code()).isEqualTo("QUOTA_EXCEEDED"));
        // neither the in-flight slot nor the single global slot may still be held
        usage.acquire(ALICE, 1).close();
        assertThatThrownBy(() -> usage.acquire(ALICE, 1)).isInstanceOfSatisfying(ApiException.class,
            e -> assertThat(e.code()).isEqualTo("QUOTA_EXCEEDED"));
        usage.acquire(BOB, 1).close();
    }

    @Test
    void platformAdminUnlimited() {
        var usage = service(true, 1, 1, 1, 6);
        for (int i = 0; i < 5; i++) {
            usage.acquire(ROOT, 1).close();
        }
        try (var first = usage.acquire(ROOT, 1); var second = usage.acquire(ROOT, 1)) {
            assertThat(first).isNotNull();
            assertThat(second).isNotNull();
        }
        assertThat(mongo.getCollection("usage").countDocuments()).isZero();
        assertThat(usage.today(ROOT)).isEqualTo(new UsageService.Usage(0, 0));
        verify(store, never()).audit(ROOT, "QUOTA_EXCEEDED", null, false, 0);
    }

    @Test
    void privateModeOnlyGlobalSlot() {
        var usage = service(false, 1, 1, 1, 2);
        try (var first = usage.acquire(ALICE, 1); var second = usage.acquire(ALICE, 1)) {
            assertThat(first).isNotNull();
            assertThatThrownBy(() -> usage.acquire(ALICE, 1)).isInstanceOfSatisfying(ApiException.class, e -> {
                assertThat(e.code()).isEqualTo("ANALYTICS_BUSY");
                assertThat(e.status().value()).isEqualTo(429);
                assertThat(e.getMessage()).isEqualTo("The analytics service is busy.");
            });
            assertThat(second).isNotNull();
        }
        assertThat(mongo.getCollection("usage").countDocuments()).isZero();
        usage.acquire(ALICE, 1).close();
    }

    @Test
    void globalCeilingRejects() {
        var usage = service(true, 50, 1, 2, 6);
        usage.acquire(ALICE, 1).close();
        usage.acquire(BOB, 1).close();
        var carol = user("carol", false);
        assertThatThrownBy(() -> usage.acquire(carol, 1)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo("QUOTA_EXCEEDED");
            assertThat(e.getMessage()).isEqualTo("DataTalk has reached today's question limit. Try again tomorrow.");
        });
        // the per-user increment was rolled back, and the in-flight slot released
        assertThat(usage.today(carol).questionsToday()).isZero();
        assertThat(mongo.getCollection("usage").countDocuments(new org.bson.Document("_id", "global:2026-12-19")
            .append("questions", 2))).isEqualTo(1);
        verify(store).audit(carol, "QUOTA_EXCEEDED", null, false, 0);
        clock.set(Instant.parse("2026-12-20T00:00:00Z"));
        usage.acquire(carol, 1).close();
    }

    @Test
    void dayRollsOverAtUtcMidnight() {
        var usage = service(true, 1, 1, 0, 6);
        clock.set(Instant.parse("2026-12-19T23:59:59Z"));
        usage.acquire(ALICE, 1).close();
        assertThatThrownBy(() -> usage.acquire(ALICE, 1)).isInstanceOf(ApiException.class);
        clock.set(Instant.parse("2026-12-20T00:00:00Z"));
        usage.acquire(ALICE, 1).close();
        assertThat(usage.today(ALICE)).isEqualTo(new UsageService.Usage(1, 1));
        var doc = mongo.getCollection("usage").find(new org.bson.Document("_id", "alice:2026-12-20")).first();
        assertThat(doc).isNotNull();
        assertThat(doc.getString("day")).isEqualTo("2026-12-20");
        assertThat(doc.getString("userId")).isEqualTo("alice");
        assertThat(doc.getString("workspaceId")).isEqualTo("ws_alice");
        assertThat(doc.getDate("expiresAt").toInstant()).isEqualTo(Instant.parse("2027-01-29T00:00:00Z"));
    }

    @Test
    void firstInsertRaceDoesNotLoseOrOvercount() throws Exception {
        int threads = 12;
        var usage = service(true, 50, 20, 0, 64);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                Callable<Boolean> task = () -> {
                    start.await();
                    try (var permit = usage.acquire(ALICE, 1)) {
                        return permit != null;
                    }
                };
                results.add(pool.submit(task));
            }
            start.countDown();
            for (var result : results) {
                assertThat(result.get()).isTrue();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(usage.today(ALICE).questionsToday()).isEqualTo(threads);
    }

    private static AuthenticatedUser user(String id, boolean platformAdmin) {
        return new AuthenticatedUser(id, "ws_" + id, id + "@example.test", id, "ADMIN", platformAdmin);
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        MutableClock(Instant start) {
            now = new AtomicReference<>(start);
        }

        void set(Instant instant) {
            now.set(instant);
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
    }
}
