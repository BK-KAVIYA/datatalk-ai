package ai.datatalk.shared;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;

public record Schema(String connectionId, List<Entity> entities) {
    public record Entity(String name, String entityType, List<Field> fields, List<Relationship> relationships,
                         @JsonInclude(JsonInclude.Include.NON_NULL) EntityMetadata metadata) {
        public Entity(String name, String entityType, List<Field> fields, List<Relationship> relationships) {
            this(name, entityType, fields, relationships, null);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public record EntityMetadata(List<String> primaryKey, List<Index> indexes,
                                 Map<String, String> fieldDescriptions, Map<String, Double> fieldOccurrences) {}

    public record Field(String name, String dataType, boolean nullable) {}
    public record Relationship(String field, String targetEntity, String targetField) {}
    public record Index(String name, List<String> fields, boolean unique) {}
}
