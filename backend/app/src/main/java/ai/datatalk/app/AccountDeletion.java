package ai.datatalk.app;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

import java.util.List;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

/**
 * Removes a public user's account and everything in their personal workspace. Not transactional: the user record is
 * removed last, so a failure part-way leaves the account in place and the deletion can be retried. Audit logs are kept.
 */
@Component
class AccountDeletion {
    private static final List<String> WORKSPACE_COLLECTIONS = List.of("conversations", "queryExecutions", "savedQueries",
        "dashboards", "reports", "businessGlossary", "businessMetrics", RelationshipsController.COLLECTION,
        "benchmarkRuns", UsageService.COLLECTION);
    private final MongoTemplate mongo;
    private final Workspaces workspaces;
    private final ConnectionService connections;

    AccountDeletion(MongoTemplate mongo, Workspaces workspaces, ConnectionService connections) {
        this.mongo = mongo;
        this.workspaces = workspaces;
        this.connections = connections;
    }

    /** Checks the caller may delete their own workspace; throws 403 otherwise. */
    void requireDeletable(AuthenticatedUser actor) {
        if (actor.platformAdmin() || !workspaces.ownerOf(actor.workspaceId()).filter(actor.id()::equals).isPresent()) {
            throw ApiException.forbidden("This account cannot be deleted here.");
        }
    }

    void delete(AuthenticatedUser actor) {
        String workspaceId = actor.workspaceId();
        List<String> connectionIds = mongo.find(query(where("workspaceId").is(workspaceId)), Document.class, "connections")
            .stream().map(document -> document.getString("_id")).toList();
        for (String id : connectionIds) {
            try {
                connections.delete(actor, id);
            } catch (ApiException alreadyGone) {
                if (alreadyGone.status() != org.springframework.http.HttpStatus.NOT_FOUND) {
                    throw alreadyGone;
                }
            }
        }
        mongo.remove(query(where("workspaceId").is(workspaceId)), "connections");
        for (String collection : WORKSPACE_COLLECTIONS) {
            mongo.remove(query(where("workspaceId").is(workspaceId)), collection);
        }
        mongo.remove(query(where("userId").is(actor.id())), "refreshTokens");
        mongo.remove(query(where("userId").is(actor.id())), AuthService.LINK_TICKETS);
        mongo.remove(query(where("_id").is(workspaceId)), "workspaces");
        mongo.remove(query(where("_id").is(actor.id())), "users");
    }
}
