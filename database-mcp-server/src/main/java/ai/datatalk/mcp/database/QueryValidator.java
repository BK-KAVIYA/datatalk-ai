package ai.datatalk.mcp.database;

import ai.datatalk.mcp.McpSettings;
import ai.datatalk.shared.Schema;
import ai.datatalk.shared.Uql;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
class QueryValidator {
    private static final Set<String> NUMBERS = Set.of("INTEGER", "DECIMAL", "NUMBER");
    private static final Set<String> SCALARS = Set.of(
            "INTEGER", "DECIMAL", "NUMBER", "STRING", "BOOLEAN", "DATE", "DATETIME", "OBJECT_ID"
    );
    private final McpSettings settings;

    QueryValidator(McpSettings settings) {
        this.settings = settings;
    }

    ValidatedQuery validate(Schema schema, Uql query) {
        if (query == null || !"1.0".equals(query.version()) || query.operation() == null) {
            throw DatabaseFailure.invalid("Supply a version 1.0 read-only query and its operation.");
        }
        bounded(query.fields(), 40, "fields");
        bounded(query.dimensions(), 16, "dimensions");
        bounded(query.metrics(), 12, "metrics");
        bounded(query.dateGroups(), 6, "date groups");
        bounded(query.filters(), 24, "filters");
        bounded(query.sort(), 10, "sort fields");
        bounded(query.joins(), 3, "joins");

        Schema.Entity source = entity(schema, query.source());
        Map<String, ValidatedQuery.ResolvedField> available = resolveFields(schema, query, source);
        Set<String> columns = new LinkedHashSet<>();

        switch (query.operation()) {
            case SELECT, FIND, DISTINCT -> {
                if (!query.metrics().isEmpty() || !query.dimensions().isEmpty() || !query.dateGroups().isEmpty()) {
                    throw DatabaseFailure.invalid(query.operation() + " cannot have metrics, dimensions or date groups. "
                            + "Use operation AGGREGATE to count, sum or group, with the grouping fields as dimensions.");
                }
                if (query.fields().isEmpty()) {
                    throw DatabaseFailure.invalid("Specify output fields for " + query.operation() + ".");
                }
                for (String name : query.fields()) {
                    scalar(available, name);
                    addColumn(columns, name);
                }
            }
            case COUNT -> {
                if (!query.fields().isEmpty() || !query.dimensions().isEmpty() ||
                        !query.dateGroups().isEmpty() || !query.metrics().isEmpty()) {
                    throw DatabaseFailure.invalid("COUNT returns one count. Use AGGREGATE for grouped counts.");
                }
                columns.add("count");
            }
            case AGGREGATE -> {
                if (!query.fields().isEmpty() || query.metrics().isEmpty()) {
                    throw DatabaseFailure.invalid("Specify one or more aggregation metrics.");
                }
                for (String name : query.dimensions()) {
                    scalar(available, name);
                    addColumn(columns, name);
                }
                for (var date : query.dateGroups()) {
                    String type = scalar(available, date.field()).field().dataType();
                    if (!Set.of("DATE", "DATETIME").contains(type) || date.unit() == null) {
                        throw DatabaseFailure.invalid("Date grouping needs a DATE or DATETIME field and a unit; '"
                                + date.field() + "' is " + type + ". Date fields: " + names(available, Set.of("DATE", "DATETIME")) + ".");
                    }
                    addColumn(columns, alias(date.alias()));
                }
                for (var metric : query.metrics()) {
                    if (metric.function() == null) {
                        throw DatabaseFailure.invalid("Specify a metric function.");
                    }
                    if (!(metric.function() == Uql.Function.COUNT && "*".equals(metric.field()))) {
                        String type = scalar(available, metric.field()).field().dataType();
                        if (metric.function() != Uql.Function.COUNT && !NUMBERS.contains(type)) {
                            throw DatabaseFailure.invalid(metric.function() + " needs a numeric field; '" + metric.field()
                                    + "' is " + type + ". Numeric fields: " + names(available, NUMBERS) + ".");
                        }
                    }
                    addColumn(columns, alias(metric.alias()));
                }
            }
        }

        for (var filter : query.filters()) {
            try {
                validateFilter(filter, scalar(available, filter.field()).field().dataType());
            } catch (DatabaseFailure failure) {
                if (failure.getMessage().startsWith("Field '")) {
                    throw failure;
                }
                throw DatabaseFailure.invalid("Filter on '" + filter.field() + "': " + failure.getMessage());
            }
        }
        for (var sort : query.sort()) {
            if (sort.direction() == null || !columns.contains(sort.field())) {
                throw DatabaseFailure.invalid("Sort by '" + sort.field() + "' with ASC or DESC, using one of the output columns: "
                        + String.join(", ", columns) + ". Add the field to the output first if needed.");
            }
        }
        int limit = query.limit() == null ? Math.min(100, settings.maxRows()) : query.limit();
        int offset = query.offset() == null ? 0 : query.offset();
        if (limit < 1 || limit > settings.maxRows() || offset < 0 || offset > 50_000) {
            throw DatabaseFailure.invalid("The limit or offset is outside server bounds.");
        }
        return new ValidatedQuery(query, source, Map.copyOf(available), List.copyOf(columns), limit, offset);
    }

    private static void validateFilter(Uql.Filter filter, String type) {
        if (filter.operator() == null) {
            throw DatabaseFailure.invalid("Specify a filter operator.");
        }
        JsonNode value = filter.value();
        switch (filter.operator()) {
            case IS_NULL, IS_NOT_NULL -> {
                if (value != null && !value.isNull()) {
                    throw DatabaseFailure.invalid("Null checks do not take a filter value.");
                }
            }
            case IN, NOT_IN, BETWEEN -> {
                if (value == null || !value.isArray() || value.isEmpty() || value.size() > 100 ||
                        (filter.operator() == Uql.Operator.BETWEEN && value.size() != 2)) {
                    throw DatabaseFailure.invalid("Supply a bounded list of filter values.");
                }
                value.forEach(item -> validateValue(item, type));
            }
            case CONTAINS, STARTS_WITH, ENDS_WITH -> {
                if (!type.equals("STRING")) {
                    throw DatabaseFailure.invalid("Text matching requires a string field.");
                }
                validateValue(value, type);
            }
            default -> validateValue(value, type);
        }
    }

    private static void validateValue(JsonNode value, String type) {
        if (value == null || value.isNull()) {
            throw DatabaseFailure.invalid("Use an explicit null-check operator for null values.");
        }
        boolean valid = switch (type) {
            case "INTEGER" -> value.isIntegralNumber() && value.canConvertToLong();
            case "DECIMAL", "NUMBER" -> value.isNumber() && value.decimalValue().precision() <= 34 &&
                    Math.abs((long) value.decimalValue().scale()) <= 100;
            case "BOOLEAN" -> value.isBoolean();
            case "STRING" -> value.isTextual() && value.textValue().length() <= 2048;
            case "DATE", "DATETIME" -> value.isTextual() && validDate(value.textValue(), type);
            case "OBJECT_ID" -> value.isTextual() && value.textValue().matches("[0-9a-fA-F]{24}");
            default -> false;
        };
        if (!valid) {
            throw DatabaseFailure.invalid("A filter value does not match its field type " + type + ".");
        }
    }

    private static boolean validDate(String value, String type) {
        try {
            if (type.equals("DATE")) {
                LocalDate.parse(value);
            } else {
                parseInstant(value);
            }
            return value.matches("[0-9]{4}-.*") && value.length() <= 40;
        } catch (DateTimeException error) {
            return false;
        }
    }

    static Instant parseInstant(String value) {
        if (value.length() == 10) {
            return LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toInstant();
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeException ignored) {
            return LocalDateTime.parse(value).toInstant(ZoneOffset.UTC);
        }
    }

    private static Map<String, ValidatedQuery.ResolvedField> resolveFields(
            Schema schema, Uql query, Schema.Entity source
    ) {
        Map<String, ValidatedQuery.ResolvedField> fields = new LinkedHashMap<>();
        appendFields(fields, source, -1);
        Set<String> targets = new HashSet<>();
        for (int index = 0; index < query.joins().size(); index++) {
            Uql.Join join = query.joins().get(index);
            if (!targets.add(join.targetEntity()) || source.name().equals(join.targetEntity()) ||
                    !source.relationships().contains(
                            new Schema.Relationship(join.field(), join.targetEntity(), join.targetField()))) {
                String reverse = schema.entities().stream().filter(candidate -> candidate.name().equals(join.targetEntity()))
                        .flatMap(candidate -> candidate.relationships().stream()
                                .filter(link -> link.targetEntity().equals(source.name()))
                                .map(link -> " Joins only follow a foreign key from the source. Use " + candidate.name()
                                        + " as the source and join " + link.field() + " -> " + source.name() + "."
                                        + link.targetField() + "; to rank " + source.name() + " by " + candidate.name()
                                        + ", use AGGREGATE on " + candidate.name() + " with dimensions " + link.field()
                                        + " and " + source.name() + ".<field>."))
                        .findFirst().orElse("");
                throw DatabaseFailure.invalid("Join " + source.name() + "." + join.field() + " -> " + join.targetEntity() + "."
                        + join.targetField() + " is not an approved relationship." + reverse + " "
                        + (source.relationships().isEmpty() ? source.name() + " has no approved relationships."
                        : "Approved: " + source.relationships().stream().map(link -> link.field() + " -> "
                        + link.targetEntity() + "." + link.targetField()).collect(java.util.stream.Collectors.joining(", ")) + "."));
            }
            var target = entity(schema, join.targetEntity());
            scalar(fields, join.field());
            if (target.fields().stream().noneMatch(field -> field.name().equals(join.targetField()) &&
                    SCALARS.contains(field.dataType()))) {
                throw DatabaseFailure.invalid("The relationship target field is unavailable.");
            }
            appendFields(fields, target, index);
        }
        return fields;
    }

    private static void appendFields(
            Map<String, ValidatedQuery.ResolvedField> fields, Schema.Entity entity, int joinIndex
    ) {
        for (var field : entity.fields()) {
            String name = joinIndex < 0 ? field.name() : entity.name() + "." + field.name();
            if (fields.putIfAbsent(name, new ValidatedQuery.ResolvedField(entity.name(), field, joinIndex)) != null) {
                throw DatabaseFailure.invalid("Selected entities have overlapping field paths.");
            }
        }
    }

    private static Schema.Entity entity(Schema schema, String name) {
        return schema.entities().stream().filter(candidate -> candidate.name().equals(name)).findFirst()
                .orElseThrow(() -> DatabaseFailure.invalid("Entity '" + name + "' is unavailable. Entities: "
                        + schema.entities().stream().map(Schema.Entity::name).limit(40)
                        .collect(java.util.stream.Collectors.joining(", ")) + "."));
    }

    private static ValidatedQuery.ResolvedField scalar(
            Map<String, ValidatedQuery.ResolvedField> fields, String name
    ) {
        var resolved = fields.get(name);
        if (resolved == null || !SCALARS.contains(resolved.field().dataType())) {
            throw DatabaseFailure.invalid("Field '" + name + "' is unavailable or not a scalar field. Available fields: "
                    + names(fields, SCALARS) + ". Joined fields are written entity.field.");
        }
        return resolved;
    }

    /** Field names of the given types, bounded so feedback stays short. */
    private static String names(Map<String, ValidatedQuery.ResolvedField> fields, Set<String> types) {
        var matching = fields.entrySet().stream().filter(entry -> types.contains(entry.getValue().field().dataType()))
                .map(Map.Entry::getKey).toList();
        if (matching.isEmpty()) {
            return "none";
        }
        return String.join(", ", matching.subList(0, Math.min(matching.size(), 50)))
                + (matching.size() > 50 ? ", ..." : "");
    }

    private static void bounded(List<?> values, int maximum, String label) {
        if (values == null || values.size() > maximum || values.stream().anyMatch(value -> value == null)) {
            throw DatabaseFailure.invalid("Supply a valid, bounded list of " + label + ".");
        }
    }

    private static void addColumn(Set<String> columns, String value) {
        if (!columns.add(value)) {
            throw DatabaseFailure.invalid("Output column '" + value + "' appears twice. Give each metric a unique alias.");
        }
    }

    private static String alias(String value) {
        if (value == null || !value.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) {
            throw DatabaseFailure.invalid("Alias '" + value + "' is invalid. Use letters, digits and underscores, starting with a letter.");
        }
        return value;
    }
}
