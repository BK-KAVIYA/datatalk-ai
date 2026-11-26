package ai.datatalk.mcp.database;

import ai.datatalk.shared.Schema;
import ai.datatalk.shared.Uql;

import java.util.List;
import java.util.Map;

record ValidatedQuery(
        Uql query, Schema.Entity source, Map<String, ResolvedField> fields,
        List<String> columns, int limit, int offset
) {
    record ResolvedField(String entity, Schema.Field field, int joinIndex) {}

    ResolvedField field(String name) {
        return fields.get(name);
    }

    boolean aggregated() {
        return query.operation() == Uql.Operation.AGGREGATE || query.operation() == Uql.Operation.COUNT;
    }
}
