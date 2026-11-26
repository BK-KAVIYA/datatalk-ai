package ai.datatalk.app;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

import ai.datatalk.mcp.DatabaseMcpClient;
import ai.datatalk.shared.ConnectionConfig.DatabaseType;
import ai.datatalk.shared.Schema;
import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/connections/{connectionId}/relationships")
class RelationshipsController {
    static final String COLLECTION = "database_relationships";
    private final MongoTemplate mongo;
    private final ConnectionService connections;
    private final WorkspaceStore store;
    private final DatabaseMcpClient mcp;

    RelationshipsController(MongoTemplate mongo, ConnectionService connections, WorkspaceStore store, DatabaseMcpClient mcp) {
        this.mongo = mongo;
        this.connections = connections;
        this.store = store;
        this.mcp = mcp;
    }

    @GetMapping
    List<ApprovedRelationship> list(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String connectionId,
                             @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "100") int size) {
        actor.requireAdmin();
        connections.requireActive(actor, connectionId);
        return mongo.find(WorkspaceStore.paginate(query(where("workspaceId").is(actor.workspaceId())
            .and("connectionId").is(connectionId)), "createdAt", page, size), ApprovedRelationship.class, COLLECTION);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    ApprovedRelationship create(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String connectionId,
                         @Valid @RequestBody RelationshipInput input) {
        actor.requireAdmin();
        if (connections.requireActive(actor, connectionId).type() != DatabaseType.MONGODB) {
            throw ApiException.badRequest("UNSUPPORTED_RELATIONSHIP", "MySQL relationships come from foreign keys.");
        }
        var schema = connections.schema(actor, connectionId, false);
        if (!hasField(schema, input.entity(), input.field()) || !hasField(schema, input.targetEntity(), input.targetField())) {
            throw ApiException.badRequest("INVALID_RELATIONSHIP", "Choose existing authorized entities and fields.");
        }
        var relationship = new ApprovedRelationship(WorkspaceStore.id(), actor.workspaceId(), connectionId, input.entity(), input.field(),
            input.targetEntity(), input.targetField(), Instant.now());
        try {
            mongo.insert(relationship, COLLECTION);
            mcp.invalidate(actor.workspaceId(), connectionId);
            store.audit(actor, "RELATIONSHIP_CREATED", connectionId, true, 0);
            return relationship;
        } catch (DuplicateKeyException duplicate) {
            throw ApiException.conflict("This relationship already exists.");
        }
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String connectionId, @PathVariable String id) {
        actor.requireAdmin();
        if (mongo.remove(query(where("_id").is(id).and("workspaceId").is(actor.workspaceId())
            .and("connectionId").is(connectionId)), COLLECTION).getDeletedCount() != 1) {
            throw ApiException.notFound("This relationship does not exist.");
        }
        mcp.invalidate(actor.workspaceId(), connectionId);
        store.audit(actor, "RELATIONSHIP_DELETED", connectionId, true, 0);
    }

    private static boolean hasField(Schema schema, String entity, String field) {
        return schema.entities().stream().filter(item -> item.name().equals(entity))
            .flatMap(item -> item.fields().stream()).anyMatch(item -> item.name().equals(field));
    }

    record ApprovedRelationship(@Id String id, @JsonIgnore String workspaceId, String connectionId, String entity,
                         String field, String targetEntity, String targetField, Instant createdAt) {}
    record RelationshipInput(@NotBlank @Size(max = 256) String entity, @NotBlank @Size(max = 256) String field,
                             @NotBlank @Size(max = 256) String targetEntity, @NotBlank @Size(max = 256) String targetField) {}
}
