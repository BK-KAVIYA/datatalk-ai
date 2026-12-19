package ai.datatalk.app;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Global concurrency slots plus, in public mode, per-user in-flight tracking and UTC-day question quotas.
 * In-flight tracking is per backend instance; quota counters live in the {@code usage} collection.
 */
@Service
class UsageService {
    static final String COLLECTION = "usage";
    private static final int RETENTION_DAYS = 40;

    private final MongoTemplate mongo;
    private final PublicSettings settings;
    private final WorkspaceStore store;
    private final Clock clock;
    private final Semaphore slots;
    private final Map<String, Integer> inFlight = new ConcurrentHashMap<>();

    @Autowired
    UsageService(MongoTemplate mongo, PublicSettings settings, WorkspaceStore store,
                 @Value("${AI_MAX_CONCURRENT_REQUESTS:6}") int maxConcurrent) {
        this(mongo, settings, store, Clock.systemUTC(), maxConcurrent);
    }

    UsageService(MongoTemplate mongo, PublicSettings settings, WorkspaceStore store, Clock clock, int maxConcurrent) {
        this.mongo = mongo;
        this.settings = settings;
        this.store = store;
        this.clock = clock;
        this.slots = new Semaphore(Math.clamp(maxConcurrent, 1, 64));
    }

    /** Takes a global slot and, when quotas apply, a per-user slot plus {@code cost} questions. Close the permit when done. */
    Permit acquire(AuthenticatedUser actor, int cost) {
        if (!slots.tryAcquire()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "ANALYTICS_BUSY", "The analytics service is busy.");
        }
        boolean userSlot = false;
        try {
            if (enforced(actor)) {
                takeUserSlot(actor.id());
                userSlot = true;
                consume(actor, cost);
            }
            return new Permit(userSlot ? actor.id() : null);
        } catch (RuntimeException failure) {
            if (userSlot) {
                releaseUserSlot(actor.id());
            }
            slots.release();
            throw failure;
        }
    }

    Usage today(AuthenticatedUser actor) {
        if (!enforced(actor)) {
            return new Usage(0, 0);
        }
        Document document = mongo.findById(userKey(actor.id(), day()), Document.class, COLLECTION);
        return new Usage(document == null ? 0 : document.getInteger("questions", 0), settings.dailyQuestions());
    }

    private boolean enforced(AuthenticatedUser actor) {
        return settings.publicMode() && !actor.platformAdmin();
    }

    private void takeUserSlot(String userId) {
        int max = Math.max(1, settings.maxInFlight());
        boolean[] taken = {false};
        inFlight.compute(userId, (key, count) -> {
            int current = count == null ? 0 : count;
            if (current >= max) {
                return count;
            }
            taken[0] = true;
            return current + 1;
        });
        if (!taken[0]) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "REQUEST_IN_PROGRESS",
                "You already have a question running.");
        }
    }

    private void releaseUserSlot(String userId) {
        inFlight.computeIfPresent(userId, (key, count) -> count <= 1 ? null : count - 1);
    }

    private void consume(AuthenticatedUser actor, int cost) {
        String day = day();
        int userLimit = settings.dailyQuestions();
        int globalLimit = settings.globalDailyQuestions();
        String userId = userKey(actor.id(), day);
        if (!increment(userId, actor, day, cost, userLimit)) {
            reject(actor, "You've used today's " + userLimit + " questions. The limit resets at 00:00 UTC.");
        }
        if (globalLimit > 0 && !increment("global:" + day, null, day, cost, globalLimit)) {
            mongo.updateFirst(Query.query(Criteria.where("_id").is(userId)), new Update().inc("questions", -cost),
                COLLECTION);
            reject(actor, "DataTalk has reached today's question limit. Try again tomorrow.");
        }
    }

    private void reject(AuthenticatedUser actor, String message) {
        store.audit(actor, "QUOTA_EXCEEDED", null, false, 0);
        throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "QUOTA_EXCEEDED", message);
    }

    /**
     * Atomically adds {@code cost} when the counter stays within {@code limit} (0 = unlimited). A document that exists
     * but is over the limit fails the conditional upsert with a duplicate key. The same error also occurs when another
     * request created the first document of the day between our query and insert, so one retry distinguishes the two:
     * the retry then matches the new document, or fails again because the counter really is over the limit.
     */
    private boolean increment(String id, AuthenticatedUser actor, String day, int cost, int limit) {
        if (limit > 0 && cost > limit) {
            return false;
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            var criteria = Criteria.where("_id").is(id);
            if (limit > 0) {
                criteria = criteria.and("questions").lte(limit - cost);
            }
            var update = new Update().inc("questions", cost).setOnInsert("day", day)
                .setOnInsert("expiresAt", Date.from(LocalDate.parse(day).plusDays(RETENTION_DAYS)
                    .atStartOfDay(ZoneOffset.UTC).toInstant()));
            if (actor != null) {
                update.setOnInsert("userId", actor.id()).setOnInsert("workspaceId", actor.workspaceId());
            }
            try {
                mongo.findAndModify(Query.query(criteria), update, FindAndModifyOptions.options().upsert(true).returnNew(true),
                    Document.class, COLLECTION);
                return true;
            } catch (DuplicateKeyException duplicate) {
                // retry once, then treat as over the limit
            }
        }
        return false;
    }

    private String day() {
        return LocalDate.now(clock.withZone(ZoneOffset.UTC)).toString();
    }

    private static String userKey(String userId, String day) {
        return userId + ":" + day;
    }

    record Usage(int questionsToday, int dailyLimit) {}

    final class Permit implements AutoCloseable {
        private final String userId;
        private final AtomicBoolean closed = new AtomicBoolean();

        private Permit(String userId) {
            this.userId = userId;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                try {
                    if (userId != null) {
                        releaseUserSlot(userId);
                    }
                } finally {
                    slots.release();
                }
            }
        }
    }
}
