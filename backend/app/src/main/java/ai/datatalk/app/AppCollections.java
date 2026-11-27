package ai.datatalk.app;

import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.domain.Sort.Direction;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;

import java.time.Duration;

@Configuration
class AppCollections {
    @Bean
    ApplicationRunner ensureIndexes(MongoTemplate mongo) {
        return args -> {
            mongo.indexOps("users").createIndex(new Index("email", Direction.ASC).unique());
            mongo.indexOps("refreshTokens").createIndex(new Index("tokenHash", Direction.ASC).unique());
            mongo.indexOps("refreshTokens").createIndex(new Index("expiresAt", Direction.ASC).expire(Duration.ZERO));
            mongo.indexOps("refreshTokens").createIndex(new Index("userId", Direction.ASC).on("lastUsedAt", Direction.DESC));
            mongo.indexOps("refreshTokens").createIndex(new Index("previousTokenHash", Direction.ASC).sparse());
            mongo.indexOps("users").createIndex(new Index("googleSubject", Direction.ASC).unique().sparse());
            mongo.indexOps("users").createIndex(new Index("workspaceId", Direction.ASC).on("displayName", Direction.ASC));
            mongo.indexOps("authTokens").createIndex(new Index("expiresAt", Direction.ASC).expire(Duration.ZERO));
            mongo.indexOps("oauthStates").createIndex(new Index("expiresAt", Direction.ASC).expire(Duration.ZERO));
            mongo.indexOps("authTokens").createIndex(new Index("userId", Direction.ASC).on("purpose", Direction.ASC)
                .on("createdAt", Direction.DESC));
            mongo.indexOps("connections").createIndex(new Index("workspaceId", Direction.ASC).on("name", Direction.ASC));
            mongo.indexOps("conversations").createIndex(new Index("workspaceId", Direction.ASC)
                .on("ownerId", Direction.ASC).on("updatedAt", Direction.DESC));
            mongo.indexOps("queryExecutions").createIndex(new Index("workspaceId", Direction.ASC)
                .on("ownerId", Direction.ASC).on("createdAt", Direction.DESC));
            mongo.indexOps("queryExecutions").createIndex(new Index("expiresAt", Direction.ASC).expire(Duration.ZERO));
            mongo.indexOps("queryExecutions").createIndex(new Index("conversationId", Direction.ASC)
                .on("createdAt", Direction.DESC));
            mongo.indexOps("auditLogs").createIndex(new Index("workspaceId", Direction.ASC)
                .on("createdAt", Direction.DESC));
            mongo.indexOps("auditLogs").createIndex(new Index("expiresAt", Direction.ASC).expire(Duration.ZERO));
            for (String collection : new String[]{"savedQueries", "dashboards", "reports", "businessGlossary", "businessMetrics"}) {
                mongo.indexOps(collection).createIndex(new Index("workspaceId", Direction.ASC).on("ownerId", Direction.ASC)
                    .on("createdAt", Direction.DESC));
            }
            mongo.indexOps("dashboards").createIndex(new Index("workspaceId", Direction.ASC).on("updatedAt", Direction.DESC));
            mongo.indexOps(RelationshipsController.COLLECTION).createIndex(new Index("workspaceId", Direction.ASC)
                .on("connectionId", Direction.ASC).on("entity", Direction.ASC).on("field", Direction.ASC)
                .on("targetEntity", Direction.ASC).on("targetField", Direction.ASC).unique());
            mongo.indexOps("reports").createIndex(new Index("expiresAt", Direction.ASC).expire(Duration.ZERO));
            mongo.indexOps("businessGlossary").createIndex(new Index("workspaceId", Direction.ASC)
                .on("nameKey", Direction.ASC).unique());
            mongo.indexOps("businessMetrics").createIndex(new Index("workspaceId", Direction.ASC)
                .on("name", Direction.ASC).unique());
        };
    }
}
