package ai.datatalk.shared;

import org.springframework.data.annotation.Id;

import java.util.List;

public record ConnectionConfig(
    @Id String id, String workspaceId, String name, DatabaseType type,
    String host, int port, String database, String username, String encryptedSecret,
    String authDatabase, String tlsMode, String replicaSet,
    int connectTimeoutSeconds, int queryTimeoutSeconds, int maxPoolSize,
    boolean enabled, List<String> allowedEntities, List<String> excludedFields
) {
    public enum DatabaseType { MYSQL, MONGODB }

    public ConnectionConfig {
        allowedEntities = allowedEntities == null ? List.of() : List.copyOf(allowedEntities);
        excludedFields = excludedFields == null ? List.of() : List.copyOf(excludedFields);
    }
}
