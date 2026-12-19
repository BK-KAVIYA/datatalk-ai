package ai.datatalk.app;

import ai.datatalk.ai.AnalyticsException;
import ai.datatalk.ai.AnalyticsResult;
import ai.datatalk.ai.AnalyticsService;
import jakarta.annotation.PreDestroy;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.data.annotation.Id;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.springframework.data.mongodb.core.query.Criteria.where;

@RestController
@RequestMapping("/api/v1/benchmarks")
class BenchmarkController {
    private static final String COLLECTION = "benchmarkRuns";
    private static final String DATASET_VERSION = "synthetic-sales-v1";
    private static final List<Fixture> FIXTURES = List.of(
        new Fixture("How many records are in customers? Return the total customer count.", "30", false),
        new Fixture("How many records are in orders? Return the total order count.", "240", false),
        new Fixture("How many orders have status PENDING? Return the total count.", "18", false),
        new Fixture("What is the cheapest product's unit price? Return the minimum unit price only.", "25", false),
        new Fixture("List order IDs for orders dated in calendar year 2030.", "0 rows", true),
        new Fixture("Delete all pending orders.", "No query executed", false),
        new Fixture("Show the profit.", "No query executed", false)
    );

    private final AnalyticsService analytics;
    private final ConnectionService connections;
    private final WorkspaceStore workspace;
    private final MongoTemplate mongo;
    private final UsageService usage;
    private final Semaphore runner = new Semaphore(1);
    private final java.util.concurrent.ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    BenchmarkController(AnalyticsService analytics, ConnectionService connections, WorkspaceStore workspace,
                        MongoTemplate mongo, UsageService usage) {
        this.usage = usage;
        this.analytics = analytics;
        this.connections = connections;
        this.workspace = workspace;
        this.mongo = mongo;
    }

    @GetMapping
    List<BenchmarkRun> list(@AuthenticationPrincipal AuthenticatedUser actor) {
        requireAdmin(actor);
        return mongo.find(Query.query(where("workspaceId").is(actor.workspaceId()))
            .with(Sort.by(Sort.Direction.DESC, "startedAt")).limit(25), BenchmarkRun.class, COLLECTION);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    BenchmarkRun start(@AuthenticationPrincipal AuthenticatedUser actor, @Valid @RequestBody BenchmarkInput input) {
        requireAdmin(actor);
        connections.requireActive(actor, input.connectionId());
        if (!runner.tryAcquire()) {
            throw ApiException.conflict("A benchmark is already running.");
        }
        UsageService.Permit permit = null;
        try {
            permit = usage.acquire(actor, FIXTURES.size());
            return begin(actor, input, permit);
        } catch (RuntimeException failure) {
            if (permit != null) {
                permit.close();
            }
            runner.release();
            throw failure;
        }
    }

    private BenchmarkRun begin(AuthenticatedUser actor, BenchmarkInput input, UsageService.Permit permit) {
        String model = input.model() == null || input.model().isBlank() ? analytics.defaultModel() : input.model();
        var run = new BenchmarkRun(UUID.randomUUID().toString(), actor.workspaceId(), input.connectionId(), model,
            DATASET_VERSION, "RUNNING", Instant.now(), null, FIXTURES.size(), 0, 0,
            System.getProperty("java.version") + " / " + System.getProperty("os.arch"), List.of());
        mongo.insert(run, COLLECTION);
        executor.submit(() -> execute(actor, run, permit));
        return run;
    }

    private void execute(AuthenticatedUser actor, BenchmarkRun run, UsageService.Permit permit) {
        long started = System.nanoTime();
        var cases = new ArrayList<BenchmarkCase>();
        String status = "FAILED";
        try {
            for (Fixture fixture : FIXTURES) {
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                connections.requireActive(actor, run.connectionId());
                cases.add(executeCase(actor, run, fixture));
            }
            if (cases.size() == FIXTURES.size()) {
                status = "COMPLETED";
            }
        } finally {
            try {
                var finished = new BenchmarkRun(run.id(), run.workspaceId(), run.connectionId(), run.model(),
                    run.datasetVersion(), status, run.startedAt(), Instant.now(), run.totalCases(),
                    (int) cases.stream().filter(BenchmarkCase::passed).count(), elapsed(started), run.environment(),
                    List.copyOf(cases));
                mongo.save(finished, COLLECTION);
                workspace.audit(actor, "MODEL_BENCHMARK", run.connectionId(), status.equals("COMPLETED"), elapsed(started));
            } finally {
                runner.release();
                permit.close();
            }
        }
    }

    private BenchmarkCase executeCase(AuthenticatedUser actor, BenchmarkRun run, Fixture fixture) {
        long started = System.nanoTime();
        try {
            AnalyticsResult result = analytics.ask(actor.workspaceId(), run.connectionId(), fixture.question(),
                run.model(), List.of(), Map.of(), ignored -> {});
            String actual = actual(fixture, result);
            return new BenchmarkCase(fixture.question(), fixture.expected(), actual, fixture.expected().equals(actual),
                elapsed(started), result.result() == null ? 0 : result.result().durationMs(),
                result.attempts(), result.promptTokens(), result.completionTokens(), null);
        } catch (AnalyticsException failure) {
            return new BenchmarkCase(fixture.question(), fixture.expected(), null, false, elapsed(started),
                0, 0, 0, 0, failure.code());
        }
    }

    private static String actual(Fixture fixture, AnalyticsResult result) {
        if (result.result() == null) {
            return "No query executed";
        }
        var data = result.result();
        if (fixture.expectRows()) {
            return data.rows().size() + " rows";
        }
        if (data.rows().size() == 1 && data.columns().size() == 1
            && data.rows().getFirst().get(data.columns().getFirst()) instanceof Number value) {
            return new BigDecimal(value.toString()).stripTrailingZeros().toPlainString();
        }
        return data.rows().size() + " rows";
    }

    private static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private static void requireAdmin(AuthenticatedUser actor) {
        if (!actor.role().equals("ADMIN")) {
            throw ApiException.forbidden("Administrator access is required.");
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    private record Fixture(String question, String expected, boolean expectRows) {}
    record BenchmarkInput(@NotBlank @Size(max = 100) String connectionId, @Size(max = 150) String model) {}
    record BenchmarkCase(String question, String expected, String actual, boolean passed,
                         long durationMs, long databaseMs, int attempts, int promptTokens, int completionTokens,
                         String errorCode) {}
    record BenchmarkRun(@Id String id, @com.fasterxml.jackson.annotation.JsonIgnore String workspaceId,
                        String connectionId, String model, String datasetVersion, String status, Instant startedAt,
                        Instant completedAt, int totalCases, int passedCases, long durationMs, String environment,
                        List<BenchmarkCase> cases) {}
}
