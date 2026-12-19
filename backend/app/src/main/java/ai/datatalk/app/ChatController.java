package ai.datatalk.app;

import ai.datatalk.ai.AnalyticsEvent;
import ai.datatalk.ai.AnalyticsException;
import ai.datatalk.ai.AnalyticsResult;
import ai.datatalk.ai.AnalyticsService;
import ai.datatalk.shared.QueryResult;
import ai.datatalk.shared.Uql;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api/v1/chat")
public class ChatController {
    private static final Logger LOG = LoggerFactory.getLogger(ChatController.class);

    private final AnalyticsService analytics;
    private final WorkspaceStore workspace;
    private final ConnectionService connections;
    private final long timeoutMs;
    private final UsageService usage;
    private final Map<RequestKey, RunningRequest> active = new ConcurrentHashMap<>();
    private final ScheduledThreadPoolExecutor heartbeats = new ScheduledThreadPoolExecutor(1,
        Thread.ofPlatform().daemon().name("chat-heartbeats-", 0).factory());

    public ChatController(AnalyticsService analytics, WorkspaceStore workspace, ConnectionService connections,
                          UsageService usage,
                          @Value("${CHAT_REQUEST_TIMEOUT_SECONDS:420}") long timeoutSeconds) {
        this.analytics = analytics;
        this.workspace = workspace;
        this.connections = connections;
        timeoutMs = TimeUnit.SECONDS.toMillis(Math.clamp(timeoutSeconds, 30, 900));
        this.usage = usage;
        heartbeats.setRemoveOnCancelPolicy(true);
    }

    @PostMapping(path = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@AuthenticationPrincipal AuthenticatedUser actor, @Valid @RequestBody ChatInput input,
                             HttpServletResponse response) {
        var conversation = workspace.conversationMetadata(actor, input.conversationId());
        connections.requireActive(actor, input.connectionId());
        var permit = usage.acquire(actor, 1);
        boolean started = false;
        try {
            var emitter = open(actor, input, response, conversation, permit);
            started = true;
            return emitter;
        } finally {
            if (!started) {
                permit.close();
            }
        }
    }

    private SseEmitter open(AuthenticatedUser actor, ChatInput input, HttpServletResponse response,
                            WorkspaceStore.ConversationMetadata conversation, UsageService.Permit permit) {
        String requestId = input.requestId() == null ? UUID.randomUUID().toString() : input.requestId();
        var key = new RequestKey(actor.workspaceId(), actor.id(), requestId);
        SseEmitter emitter = new SseEmitter(timeoutMs);
        var running = new RunningRequest();
        var loggingContext = MDC.getCopyOfContextMap();
        running.thread = Thread.ofVirtual().name("analytics-" + requestId).unstarted(() -> {
            if (loggingContext != null) {
                MDC.setContextMap(loggingContext);
            }
            long started = System.nanoTime();
            boolean success = false;
            try {
                emitProgress(emitter, input, requestId,
                    new AnalyticsEvent("REQUEST_STARTED", "Understanding your question"));
                var context = workspace.context(actor, input.conversationId(), input.connectionId());
                String model = input.model() == null ? conversation.model() : input.model();
                AnalyticsResult result = analytics.ask(actor.workspaceId(), input.connectionId(), input.question().strip(),
                    model, context, workspace.terms(actor), event -> emitProgress(emitter, input, requestId, event));
                if (Thread.currentThread().isInterrupted()) {
                    throw new CancellationException();
                }
                var stored = workspace.record(actor, input.conversationId(), input.connectionId(),
                    input.question().strip(), result);
                emit(emitter, "result", ChatResult.from(result.query() == null ? null : stored.id(), result));
                success = true;
            } catch (CancellationException exception) {
                emitFailure(emitter, "REQUEST_CANCELLED", "The analytics request was cancelled.");
            } catch (AnalyticsException exception) {
                emitFailure(emitter, exception.code(), exception.getMessage());
            } catch (ApiException exception) {
                emitFailure(emitter, exception.code(), exception.getMessage());
            } catch (RuntimeException exception) {
                LOG.warn("Analytics request {} failed ({})", requestId, exception.getClass().getSimpleName());
                emitFailure(emitter, "ANALYTICS_ERROR", "The analytics request could not be completed.");
            } finally {
                boolean interrupted = Thread.interrupted();
                try {
                    workspace.audit(actor, "QUERY_EXECUTION", input.connectionId(), success,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                } catch (RuntimeException exception) {
                    LOG.warn("Could not persist audit event for analytics request {}", requestId);
                } finally {
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    active.remove(key, running);
                    permit.close();
                    try {
                        emitter.complete();
                    } finally {
                        MDC.clear();
                    }
                }
            }
        });
        if (active.putIfAbsent(key, running) != null) {
            throw ApiException.conflict("A request with that identifier is already running.");
        }
        try {
            var heartbeat = heartbeats.scheduleAtFixedRate(() -> {
                try {
                    emitter.send(SseEmitter.event().comment("keepalive"));
                } catch (IllegalStateException | IOException exception) {
                    running.thread.interrupt();
                }
            }, 10, 10, TimeUnit.SECONDS);
            emitter.onTimeout(() -> {
                running.thread.interrupt();
                emitFailure(emitter, "REQUEST_TIMEOUT", "The analytics request timed out.");
                emitter.complete();
            });
            emitter.onError(error -> running.thread.interrupt());
            emitter.onCompletion(() -> {
                heartbeat.cancel(false);
                if (active.get(key) == running) {
                    running.thread.interrupt();
                }
            });
            response.setHeader("Cache-Control", "no-cache, no-transform");
            response.setHeader("X-Accel-Buffering", "no");
            running.thread.start();
        } catch (RuntimeException failure) {
            // The analytics thread never started, so its finally block will not run: drop the registration here.
            active.remove(key, running);
            throw failure;
        }
        return emitter;
    }

    @PostMapping("/{requestId}/cancel")
    public ResponseEntity<Void> cancel(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String requestId) {
        RunningRequest operation = active.get(new RequestKey(actor.workspaceId(), actor.id(), requestId));
        if (operation != null) {
            operation.thread.interrupt();
        }
        return ResponseEntity.noContent().build();
    }

    @PreDestroy
    void shutdown() {
        active.values().forEach(running -> running.thread.interrupt());
        heartbeats.shutdownNow();
    }

    private static void emitProgress(SseEmitter emitter, ChatInput input, String requestId, AnalyticsEvent event) {
        emit(emitter, "progress", new ChatProgress(event.stage(), event.message(), event.delta(),
            input.conversationId(), requestId, Instant.now()));
    }

    private static void emitFailure(SseEmitter emitter, String code, String message) {
        try {
            emit(emitter, "failure", Map.of("code", code, "message", message));
        } catch (CancellationException ignored) {
            // The client disconnected and no longer receives events.
        }
    }

    private static void emit(SseEmitter emitter, String name, Object data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException exception) {
            throw new CancellationException("Analytics stream closed");
        }
    }

    public record ChatInput(@NotBlank @Size(max = 100) String conversationId,
                            @NotBlank @Size(max = 100) String connectionId,
                            @NotBlank @Size(max = 2000) String question,
                            @Size(max = 150) String model,
                            @Pattern(regexp = "[A-Za-z0-9_-]{1,80}") String requestId) {}

    private record RequestKey(String workspaceId, String userId, String requestId) {}
    private static final class RunningRequest {
        private Thread thread;
    }
    public record ChatProgress(String stage, String message, String delta,
                               String conversationId, String requestId, Instant timestamp) {}
    public record ChatResult(String queryId, String summary, Uql query, QueryResult result,
                             AnalyticsResult.Chart chart, String model, long durationMs, int attempts,
                             int promptTokens, int completionTokens, String clarification) {
        static ChatResult from(String queryId, AnalyticsResult result) {
            return new ChatResult(queryId, result.summary(), result.query(), result.result(), result.chart(),
                result.model(), result.durationMs(), result.attempts(), result.promptTokens(),
                result.completionTokens(), result.clarification());
        }
    }
}
