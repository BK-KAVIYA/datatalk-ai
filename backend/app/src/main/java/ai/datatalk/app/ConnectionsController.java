package ai.datatalk.app;

import ai.datatalk.app.ConnectionService.ConnectionInput;
import ai.datatalk.app.ConnectionService.ConnectionView;
import ai.datatalk.shared.Schema;
import jakarta.validation.Valid;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/connections")
class ConnectionsController {
    private final ConnectionService connections;
    private final WorkspaceStore store;

    ConnectionsController(ConnectionService connections, WorkspaceStore store) {
        this.connections = connections;
        this.store = store;
    }

    @GetMapping
    List<ConnectionView> list(@AuthenticationPrincipal AuthenticatedUser actor,
                              @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "100") int size) {
        return connections.list(actor, WorkspaceStore.page(page), WorkspaceStore.size(size));
    }

    @GetMapping("/{id}")
    ConnectionView get(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id) {
        return connections.get(actor, id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    ConnectionView create(@AuthenticationPrincipal AuthenticatedUser actor, @Valid @RequestBody ConnectionInput input) {
        ConnectionView result = connections.create(actor, input);
        store.audit(actor, "CONNECTION_CREATE", result.id(), true, 0);
        return result;
    }

    @PutMapping("/{id}")
    ConnectionView update(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id,
                          @Valid @RequestBody ConnectionInput input) {
        return audit(actor, id, "CONNECTION_UPDATE", () -> connections.update(actor, id, input));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id) {
        audit(actor, id, "CONNECTION_DELETE", () -> {
            connections.delete(actor, id);
            return null;
        });
    }

    @PostMapping("/test")
    Map<String, Object> test(@AuthenticationPrincipal AuthenticatedUser actor, @Valid @RequestBody ConnectionInput input) {
        return audit(actor, input.id(), "CONNECTION_TEST", () -> connections.test(actor, input));
    }

    @PostMapping("/{id}/test")
    Map<String, Object> testSaved(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id) {
        return audit(actor, id, "CONNECTION_TEST", () -> connections.testSaved(actor, id));
    }

    @GetMapping("/{id}/schema")
    Schema schema(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id) {
        return audit(actor, id, "SCHEMA_DISCOVER", () -> connections.schema(actor, id, false));
    }

    @PostMapping("/{id}/refresh-schema")
    Schema refresh(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id) {
        return audit(actor, id, "SCHEMA_REFRESH", () -> connections.schema(actor, id, true));
    }

    @GetMapping("/{id}/capabilities")
    Map<String, Object> capabilities(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id) {
        return connections.capabilities(actor, id);
    }

    private <T> T audit(AuthenticatedUser actor, String id, String operation, Supplier<T> action) {
        long start = System.nanoTime();
        boolean success = false;
        try {
            T result = action.get();
            success = !(result instanceof Map<?, ?> details) || Boolean.TRUE.equals(details.get("ok"));
            return result;
        } finally {
            store.audit(actor, operation, id, success, (System.nanoTime() - start) / 1_000_000);
        }
    }
}
