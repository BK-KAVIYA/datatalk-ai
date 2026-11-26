package ai.datatalk.mcp;

import ai.datatalk.mcp.database.DatabaseFailure;
import ai.datatalk.mcp.database.DatabaseService;
import ai.datatalk.shared.ConnectionConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/internal/connections")
class InternalConnections {
    private static final Logger log = LoggerFactory.getLogger(InternalConnections.class);

    private final DatabaseService database;

    InternalConnections(DatabaseService database) {
        this.database = database;
    }

    @PostMapping("/test")
    Map<String, Object> test(
            @RequestAttribute(McpSecurity.WORKSPACE_ATTRIBUTE) String workspace,
            @RequestBody ConnectionConfig draft
    ) {
        long start = System.nanoTime();
        try {
            database.test(workspace, draft);
            log.info("event=connection_test workspace={} success=true durationMs={}", workspace, duration(start));
            return Map.of("ok", true, "message", "The database connection succeeded.");
        } catch (DatabaseFailure failure) {
            log.info("event=connection_test workspace={} success=false code={} durationMs={}",
                    workspace, failure.code(), duration(start));
            return Map.of("ok", false, "message", failure.getMessage(), "code", failure.code());
        } catch (RuntimeException failure) {
            log.info("event=connection_test workspace={} success=false type={} durationMs={}",
                    workspace, failure.getClass().getSimpleName(), duration(start));
            return Map.of("ok", false, "message", "The database connection could not be tested.");
        }
    }

    @DeleteMapping("/{connectionId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void invalidate(
            @RequestAttribute(McpSecurity.WORKSPACE_ATTRIBUTE) String workspace,
            @PathVariable String connectionId
    ) {
        database.invalidate(workspace, connectionId);
    }

    private static long duration(long start) {
        return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }
}
