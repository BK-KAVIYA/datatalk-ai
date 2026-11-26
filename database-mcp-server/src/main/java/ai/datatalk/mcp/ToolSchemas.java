package ai.datatalk.mcp;

import ai.datatalk.shared.Uql;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

final class ToolSchemas {
    static final Map<String, Object> ID = Map.of("type", "string", "pattern", "^[A-Za-z0-9_-]{1,96}$");
    static final Map<String, Object> NAME = Map.of("type", "string", "minLength", 1, "maxLength", 256);
    static final Map<String, Object> BOOLEAN = Map.of("type", "boolean");
    private static final Map<String, Object> VALUE = Map.of("type", List.of("number", "string", "boolean"));
    static final Map<String, Object> FILTERS = array(24, object(
            Map.of("field", NAME, "operator", enumeration(Uql.Operator.values()), "value",
                    Map.of("anyOf", List.of(VALUE, array(100, VALUE), Map.of("type", "null")))),
            "field", "operator"));
    static final Map<String, Object> QUERY = object(
            Map.ofEntries(
                    Map.entry("version", Map.of("type", "string", "const", "1.0")),
                    Map.entry("source", NAME),
                    Map.entry("operation", enumeration(Uql.Operation.values())),
                    Map.entry("fields", array(40, NAME)),
                    Map.entry("dimensions", array(16, NAME)),
                    Map.entry("metrics", array(12, object(
                            Map.of("field", NAME, "function", enumeration(Uql.Function.values()), "alias", NAME),
                            "field", "function", "alias"))),
                    Map.entry("filters", FILTERS),
                    Map.entry("sort", array(10, object(
                            Map.of("field", NAME, "direction", enumeration(Uql.Direction.values())),
                            "field", "direction"))),
                    Map.entry("filterLogic", enumeration(Uql.Logic.values())),
                    Map.entry("dateGroups", array(6, object(
                            Map.of("field", NAME, "unit", enumeration(Uql.DateUnit.values()), "alias", NAME),
                            "field", "unit", "alias"))),
                    Map.entry("joins", array(3, object(
                            Map.of("field", NAME, "targetEntity", NAME, "targetField", NAME),
                            "field", "targetEntity", "targetField"))),
                    Map.entry("limit", Map.of("type", List.of("integer", "null"), "minimum", 1, "maximum", 10_000)),
                    Map.entry("offset", Map.of("type", List.of("integer", "null"), "minimum", 0, "maximum", 50_000))
            ), "version", "source", "operation");

    private ToolSchemas() {}

    private static Map<String, Object> object(Map<String, Object> fields, String... required) {
        return Map.of("type", "object", "properties", fields, "required", List.of(required),
                "additionalProperties", false);
    }

    private static Map<String, Object> array(int maximum, Map<String, Object> items) {
        return Map.of("type", "array", "items", items, "maxItems", maximum);
    }

    private static Map<String, Object> enumeration(Enum<?>[] values) {
        return Map.of("type", "string", "enum", Arrays.stream(values).map(Enum::name).toList());
    }
}
