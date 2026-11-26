package ai.datatalk.app;

import ai.datatalk.app.WorkspaceStore.Conversation;
import ai.datatalk.app.WorkspaceStore.ConversationInput;
import ai.datatalk.app.WorkspaceStore.ConversationMetadata;
import ai.datatalk.app.WorkspaceStore.QueryArtifact;
import ai.datatalk.app.WorkspaceStore.SavedQueryView;
import ai.datatalk.mcp.DatabaseMcpClient;
import ai.datatalk.shared.QueryResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
class WorkspaceController {
    private final WorkspaceStore store;
    private final ConnectionService connections;
    private final DatabaseMcpClient mcp;

    WorkspaceController(WorkspaceStore store, ConnectionService connections, DatabaseMcpClient mcp) {
        this.store = store;
        this.connections = connections;
        this.mcp = mcp;
    }

    @GetMapping("/conversations")
    List<ConversationMetadata> conversations(@AuthenticationPrincipal AuthenticatedUser actor,
            @RequestParam(required = false) String search,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "100") int size) {
        return store.conversations(actor, search, page, size);
    }

    @PostMapping("/conversations")
    @ResponseStatus(HttpStatus.CREATED)
    ConversationMetadata createConversation(@AuthenticationPrincipal AuthenticatedUser actor,
            @Valid @RequestBody WorkspaceStore.ConversationInput input) {
        verifyConnection(actor, input);
        return store.createConversation(actor, input);
    }

    @GetMapping("/conversations/{id}")
    Conversation getConversation(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id) {
        return store.conversation(actor, id);
    }

    @PutMapping("/conversations/{id}")
    ConversationMetadata updateConversation(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id,
            @Valid @RequestBody WorkspaceStore.ConversationInput input) {
        verifyConnection(actor, input);
        return store.updateConversation(actor, id, input);
    }

    @DeleteMapping("/conversations/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteConversation(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id) {
        store.deleteConversation(actor, id);
    }

    @GetMapping("/queries/history")
    List<QueryArtifact> history(@AuthenticationPrincipal AuthenticatedUser actor,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "100") int size) {
        return store.history(actor, page, size);
    }

    @GetMapping("/queries/{id}")
    QueryArtifact getQuery(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id) {
        return store.queryRun(actor, id);
    }

    @PostMapping("/queries/{id}/save")
    @ResponseStatus(HttpStatus.CREATED)
    SavedQueryView saveQuery(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id,
                              @Valid @RequestBody(required = false) TitleInput input) {
        return store.save(actor, id, input == null ? null : input.title());
    }

    @PostMapping("/queries/{id}/rerun")
    QueryResult rerun(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id) {
        QueryArtifact saved = store.queryRun(actor, id);
        connections.requireActive(actor, saved.connectionId());
        QueryResult result = mcp.execute(actor.workspaceId(), saved.connectionId(), saved.query());
        store.audit(actor, "QUERY_RERUN", saved.connectionId(), true, result.durationMs());
        return result;
    }

    @GetMapping("/saved-queries")
    List<SavedQueryView> savedQueries(@AuthenticationPrincipal AuthenticatedUser actor,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "100") int size) {
        return store.saved(actor, page, size);
    }

    @PostMapping("/saved-queries/{id}/rerun")
    QueryResult rerunSaved(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id) {
        var saved = store.savedPlan(actor, id);
        connections.requireActive(actor, saved.connectionId());
        QueryResult result = mcp.execute(actor.workspaceId(), saved.connectionId(), saved.query());
        store.audit(actor, "SAVED_QUERY_RERUN", saved.connectionId(), true, result.durationMs());
        return result;
    }

    @DeleteMapping("/saved-queries/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteSaved(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id) {
        store.deleteSaved(actor, id);
    }

    @GetMapping("/glossary")
    List<WorkspaceStore.Term> glossary(@AuthenticationPrincipal AuthenticatedUser actor,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "100") int size) {
        return store.glossary(actor, page, size);
    }

    @PostMapping("/glossary")
    @ResponseStatus(HttpStatus.CREATED)
    WorkspaceStore.Term addTerm(@AuthenticationPrincipal AuthenticatedUser actor, @Valid @RequestBody TermInput input) {
        return store.addTerm(actor, input.name(), input.definition());
    }

    @DeleteMapping("/glossary/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteTerm(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id) {
        store.deleteTerm(actor, id);
    }

    @GetMapping("/audit-logs")
    List<WorkspaceStore.AuditEntry> auditLogs(@AuthenticationPrincipal AuthenticatedUser actor,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "100") int size) {
        return store.auditLog(actor, page, size);
    }

    private void verifyConnection(AuthenticatedUser actor, ConversationInput input) {
        if (input.connectionId() != null) {
            connections.requireActive(actor, input.connectionId());
        }
    }

    record TitleInput(@Size(max = 120) String title) {}
    record TermInput(@NotBlank @Size(max = 100) String name, @NotBlank @Size(max = 1000) String definition) {}
}
