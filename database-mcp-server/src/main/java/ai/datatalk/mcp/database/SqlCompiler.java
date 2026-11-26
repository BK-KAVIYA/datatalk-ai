package ai.datatalk.mcp.database;

import ai.datatalk.shared.Uql;
import com.fasterxml.jackson.databind.JsonNode;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

final class SqlCompiler {
    record Statement(String sql, List<Object> parameters) {}

    Statement compile(ValidatedQuery plan) {
        var query = plan.query();
        List<String> selections = new ArrayList<>();
        List<String> groups = new ArrayList<>();
        if (query.operation() == Uql.Operation.COUNT) {
            selections.add("COUNT(*)");
        } else if (plan.aggregated()) {
            query.dimensions().forEach(name -> groups.add(field(plan, name)));
            query.dateGroups().forEach(group -> groups.add(dateGroup(plan, group)));
            selections.addAll(groups);
            query.metrics().forEach(metric -> selections.add(metric.function().name() + "(" +
                    ("*".equals(metric.field()) ? "*" : field(plan, metric.field())) + ")"));
        } else {
            query.fields().forEach(name -> selections.add(field(plan, name)));
        }

        StringBuilder sql = new StringBuilder("SELECT ");
        if (query.operation() == Uql.Operation.DISTINCT) {
            sql.append("DISTINCT ");
        }
        for (int index = 0; index < selections.size(); index++) {
            if (index > 0) {
                sql.append(", ");
            }
            sql.append(selections.get(index)).append(" AS ").append(quoted(plan.columns().get(index)));
        }
        sql.append(" FROM ").append(quoted(plan.source().name())).append(" t0");
        for (int index = 0; index < query.joins().size(); index++) {
            var join = query.joins().get(index);
            String alias = "t" + (index + 1);
            sql.append(" INNER JOIN ").append(quoted(join.targetEntity())).append(' ').append(alias)
                    .append(" ON ").append(field(plan, join.field())).append(" = ")
                    .append(alias).append('.').append(quoted(join.targetField()));
        }

        List<Object> parameters = new ArrayList<>();
        if (!query.filters().isEmpty()) {
            sql.append(" WHERE ").append(query.filters().stream()
                    .map(filter -> filter(plan, filter, parameters))
                    .collect(Collectors.joining(" " + query.filterLogic().name() + " ")));
        }
        if (!groups.isEmpty()) {
            sql.append(" GROUP BY ").append(String.join(", ", groups));
        }
        if (!query.sort().isEmpty()) {
            sql.append(" ORDER BY ").append(query.sort().stream()
                    .map(sort -> quoted(sort.field()) + " " + sort.direction().name())
                    .collect(Collectors.joining(", ")));
        }
        sql.append(" LIMIT ? OFFSET ?");
        parameters.add(plan.limit() + 1);
        parameters.add(plan.offset());
        return new Statement(sql.toString(), List.copyOf(parameters));
    }

    private static String filter(ValidatedQuery plan, Uql.Filter filter, List<Object> parameters) {
        String field = field(plan, filter.field());
        String type = plan.field(filter.field()).field().dataType();
        JsonNode value = filter.value();
        return switch (filter.operator()) {
            case IS_NULL -> field + " IS NULL";
            case IS_NOT_NULL -> field + " IS NOT NULL";
            case IN, NOT_IN -> {
                value.forEach(item -> parameters.add(bind(item, type)));
                String terms = String.join(", ", Collections.nCopies(value.size(), "?"));
                yield field + (filter.operator() == Uql.Operator.IN ? " IN (" : " NOT IN (") + terms + ")";
            }
            case BETWEEN -> {
                value.forEach(item -> parameters.add(bind(item, type)));
                yield field + " BETWEEN ? AND ?";
            }
            case CONTAINS, STARTS_WITH, ENDS_WITH -> {
                String literal = value.textValue().replace("!", "!!").replace("%", "!%").replace("_", "!_");
                String left = filter.operator() == Uql.Operator.STARTS_WITH ? "" : "%";
                String right = filter.operator() == Uql.Operator.ENDS_WITH ? "" : "%";
                parameters.add(left + literal + right);
                yield field + " LIKE ? ESCAPE '!'";
            }
            default -> {
                parameters.add(bind(value, type));
                String operator = switch (filter.operator()) {
                    case EQ -> "=";
                    case NE -> "<>";
                    case GT -> ">";
                    case GTE -> ">=";
                    case LT -> "<";
                    case LTE -> "<=";
                    default -> throw new IllegalStateException("Unexpected comparison");
                };
                yield field + " " + operator + " ?";
            }
        };
    }

    private static Object bind(JsonNode value, String type) {
        return switch (type) {
            case "INTEGER" -> value.longValue();
            case "DECIMAL", "NUMBER" -> value.decimalValue();
            case "BOOLEAN" -> value.booleanValue();
            case "DATE" -> LocalDate.parse(value.textValue());
            case "DATETIME" -> Timestamp.from(QueryValidator.parseInstant(value.textValue()));
            default -> value.textValue();
        };
    }

    private static String field(ValidatedQuery plan, String name) {
        var resolved = plan.field(name);
        return "t" + (resolved.joinIndex() + 1) + "." + quoted(resolved.field().name());
    }

    private static String dateGroup(ValidatedQuery plan, Uql.DateGroup group) {
        String field = field(plan, group.field());
        return switch (group.unit()) {
            case YEAR -> "DATE_FORMAT(" + field + ", '%Y')";
            case QUARTER -> "CONCAT(YEAR(" + field + "), '-Q', QUARTER(" + field + "))";
            case MONTH -> "DATE_FORMAT(" + field + ", '%Y-%m')";
            case WEEK -> "DATE_FORMAT(DATE_SUB(" + field + ", INTERVAL WEEKDAY(" + field + ") DAY), '%Y-%m-%d')";
            case DAY -> "DATE_FORMAT(" + field + ", '%Y-%m-%d')";
        };
    }

    private static String quoted(String identifier) {
        char quote = 96;
        String token = String.valueOf(quote);
        return quote + identifier.replace(token, token + token) + quote;
    }
}
