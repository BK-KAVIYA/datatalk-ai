package ai.datatalk.mcp.database;

import ai.datatalk.shared.ConnectionConfig;
import ai.datatalk.shared.Schema;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.Locale;

final class SchemaPolicy {
    private static final Set<String> RESTRICTED_NAMES = Set.of(
            "password", "passhash", "secret", "apikey", "api_key", "access_token", "refresh_token");

    private SchemaPolicy() {}

    static boolean allowsEntity(ConnectionConfig config, String entity) {
        return !entity.startsWith("system.") &&
                (config.allowedEntities().isEmpty() || config.allowedEntities().contains(entity));
    }

    static boolean allowsField(ConnectionConfig config, String field) {
        if (Arrays.stream(field.toLowerCase(Locale.ROOT).split("\\.")).anyMatch(RESTRICTED_NAMES::contains)) {
            return false;
        }
        return config.excludedFields().stream()
                .noneMatch(excluded -> field.equals(excluded) || field.startsWith(excluded + ".") ||
                        excluded.startsWith(field + "."));
    }

    static boolean safeMongoPath(String field) {
        return field != null && field.matches("[^$.\\x00]+(\\.[^$.\\x00]+)*");
    }

    static List<Schema.Relationship> visibleRelationships(
            ConnectionConfig config, List<Schema.Relationship> relationships
    ) {
        return relationships.stream().filter(rel -> allowsEntity(config, rel.targetEntity()) &&
                allowsField(config, rel.field()) && allowsField(config, rel.targetField())).toList();
    }
}
