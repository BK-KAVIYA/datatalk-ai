package ai.datatalk.app;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

@Component
class Workspaces {
    private static final String COLLECTION = "workspaces";
    private final MongoTemplate mongo;

    Workspaces(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    String createPersonal(String ownerId) {
        String id = "ws_" + UUID.randomUUID();
        mongo.insert(new Document("_id", id).append("ownerId", ownerId)
            .append("createdAt", java.util.Date.from(Instant.now())).append("plan", "free"), COLLECTION);
        return id;
    }

    Optional<String> ownerOf(String workspaceId) {
        Document found = mongo.findOne(query(where("_id").is(workspaceId)), Document.class, COLLECTION);
        return found == null ? Optional.empty() : Optional.ofNullable(found.getString("ownerId"));
    }
}
