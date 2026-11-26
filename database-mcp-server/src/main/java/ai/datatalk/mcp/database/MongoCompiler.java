package ai.datatalk.mcp.database;

import ai.datatalk.shared.Uql;
import com.fasterxml.jackson.databind.JsonNode;
import org.bson.Document;
import org.bson.types.Decimal128;
import org.bson.types.ObjectId;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

final class MongoCompiler {
    private static final String TEMP = "_datatalk_";

    List<Document> compile(ValidatedQuery plan, boolean redactValues) {
        var query = plan.query();
        List<Document> stages = new ArrayList<>();
        for (int index = 0; index < query.joins().size(); index++) {
            Uql.Join join = query.joins().get(index);
            String internal = TEMP + "join" + index;
            stages.add(new Document("$match", new Document("$expr", scalarType(plan, join.field()))));
            stages.add(new Document("$lookup", new Document("from", join.targetEntity())
                    .append("localField", join.field())
                    .append("foreignField", join.targetField())
                    .append("as", internal)));
            stages.add(new Document("$unwind", "$" + internal));
            stages.add(new Document("$match", new Document("$expr",
                    scalarType(plan, join.targetEntity() + "." + join.targetField()))));
        }
        if (!query.filters().isEmpty()) {
            List<Document> filters = query.filters().stream()
                    .map(filter -> match(plan, filter, redactValues)).toList();
            String logic = query.filterLogic() == Uql.Logic.AND ? "$and" : "$or";
            stages.add(new Document("$match", new Document(logic, filters)));
        }

        if (query.operation() == Uql.Operation.COUNT) {
            stages.add(new Document("$count", outputKey(0)));
        } else if (query.operation() == Uql.Operation.DISTINCT) {
            var fields = query.fields().stream().map(name -> scalarValue(plan, name)).toList();
            stages.add(new Document("$group", new Document("_id", groupKey(fields))));
            stages.add(new Document("$project", projectGroups(fields.size())));
        } else if (plan.aggregated()) {
            addGrouping(plan, stages);
        } else {
            Document project = new Document("_id", 0);
            for (int index = 0; index < query.fields().size(); index++) {
                project.put(outputKey(index), scalarValue(plan, query.fields().get(index)));
            }
            stages.add(new Document("$project", project));
        }

        if (!query.sort().isEmpty()) {
            Document sort = new Document();
            for (var key : query.sort()) {
                sort.put(outputKey(plan.columns().indexOf(key.field())), key.direction() == Uql.Direction.ASC ? 1 : -1);
            }
            stages.add(new Document("$sort", sort));
        }
        if (plan.offset() > 0) {
            stages.add(new Document("$skip", plan.offset()));
        }
        stages.add(new Document("$limit", plan.limit() + 1));
        return List.copyOf(stages);
    }

    private static Document match(ValidatedQuery plan, Uql.Filter filter, boolean redacted) {
        String field = path(plan, filter.field());
        String type = plan.field(filter.field()).field().dataType();
        JsonNode value = filter.value();
        if (filter.operator() == Uql.Operator.IS_NULL) {
            return new Document("$expr", hasType(field, List.of("missing", "null")));
        }
        Document requiredType = new Document("$expr", scalarType(plan, filter.field()));
        if (filter.operator() == Uql.Operator.IS_NOT_NULL) {
            return requiredType;
        }
        Document predicate = switch (filter.operator()) {
            case BETWEEN -> new Document(field, new Document("$gte", value(value.get(0), type, redacted))
                    .append("$lte", value(value.get(1), type, redacted)));
            case IN, NOT_IN -> {
                List<Object> values = new ArrayList<>();
                value.forEach(item -> values.add(value(item, type, redacted)));
                if (filter.operator() == Uql.Operator.IN) {
                    yield new Document(field, new Document("$in", values));
                }
                yield new Document(field, new Document("$nin", values));
            }
            case CONTAINS, STARTS_WITH, ENDS_WITH -> {
                String literal = Pattern.quote(redacted ? "?" : value.textValue());
                String prefix = filter.operator() == Uql.Operator.STARTS_WITH ? "^" : "";
                String suffix = filter.operator() == Uql.Operator.ENDS_WITH ? "$" : "";
                yield new Document(field, new Document("$regex", prefix + literal + suffix));
            }
            default -> {
                String operator = "$" + filter.operator().name().toLowerCase(java.util.Locale.ROOT);
                yield new Document(field, new Document(operator, value(value, type, redacted)));
            }
        };
        return new Document("$and", List.of(predicate, requiredType));
    }

    private static Object value(JsonNode json, String type, boolean redacted) {
        if (redacted) {
            return "?";
        }
        return switch (type) {
            case "INTEGER" -> json.longValue();
            case "DECIMAL", "NUMBER" -> new Decimal128(json.decimalValue());
            case "BOOLEAN" -> json.booleanValue();
            case "DATE", "DATETIME" -> Date.from(QueryValidator.parseInstant(json.textValue()));
            case "OBJECT_ID" -> new ObjectId(json.textValue());
            default -> json.textValue();
        };
    }

    private static void addGrouping(ValidatedQuery plan, List<Document> stages) {
        var query = plan.query();
        List<Object> dimensions = new ArrayList<>();
        query.dimensions().forEach(name -> dimensions.add(scalarValue(plan, name)));
        query.dateGroups().forEach(group -> dimensions.add(dateGroup(plan, group)));
        Document group = new Document("_id", dimensions.isEmpty() ? null : groupKey(dimensions));
        Document project = projectGroups(dimensions.size());
        for (int index = 0; index < query.metrics().size(); index++) {
            int columnIndex = dimensions.size() + index;
            var metric = query.metrics().get(index);
            String key = outputKey(columnIndex);
            if (metric.function() == Uql.Function.COUNT) {
                group.put(key, new Document("$sum", "*".equals(metric.field()) ? 1 :
                        countIfPresent(scalarValue(plan, metric.field()))));
                project.put(key, 1);
            } else {
                var field = scalarValue(plan, metric.field());
                String operator = "$" + metric.function().name().toLowerCase(java.util.Locale.ROOT);
                group.put(key, new Document(operator, field));
                if (metric.function() == Uql.Function.SUM) {
                    String present = TEMP + "present" + columnIndex;
                    group.put(present, new Document("$sum", countIfPresent(field)));
                    project.put(key, new Document("$cond", java.util.Arrays.asList(
                            new Document("$gt", List.of("$" + present, 0)), "$" + key, null)));
                } else {
                    project.put(key, 1);
                }
            }
        }
        stages.add(new Document("$group", group));
        stages.add(new Document("$project", project));
    }

    private static Document countIfPresent(Document expression) {
        return new Document("$cond", List.of(new Document("$in", List.of(
                new Document("$type", expression), List.of("missing", "null"))), 0, 1));
    }

    private static Document groupKey(List<?> expressions) {
        Document key = new Document();
        IntStream.range(0, expressions.size()).forEach(index -> key.put(outputKey(index),
                new Document("$ifNull", java.util.Arrays.asList(expressions.get(index), null))));
        return key;
    }

    private static Document projectGroups(int size) {
        Document project = new Document("_id", 0);
        IntStream.range(0, size).forEach(index -> project.put(outputKey(index), "$_id." + outputKey(index)));
        return project;
    }

    private static Document dateGroup(ValidatedQuery plan, Uql.DateGroup group) {
        var expression = scalarValue(plan, group.field());
        if (group.unit() == Uql.DateUnit.QUARTER) {
            Document year = dateFormat(expression, "%Y");
            Document zeroBasedMonth = new Document("$subtract", List.of(new Document("$month", expression), 1));
            Document quarter = new Document("$add", List.of(
                    new Document("$floor", new Document("$divide", List.of(zeroBasedMonth, 3))), 1));
            return new Document("$concat", List.of(year, "-Q", new Document("$toString", quarter)));
        }
        if (group.unit() == Uql.DateUnit.WEEK) {
            var monday = new Document("$dateTrunc", new Document("date", expression)
                    .append("unit", "week").append("timezone", "UTC").append("startOfWeek", "monday"));
            return dateFormat(monday, "%Y-%m-%d");
        }
        return dateFormat(expression, switch (group.unit()) {
            case YEAR -> "%Y";
            case MONTH -> "%Y-%m";
            default -> "%Y-%m-%d";
        });
    }

    private static Document dateFormat(Object expression, String format) {
        return new Document("$dateToString", new Document("date", expression)
                .append("format", format).append("timezone", "UTC"));
    }

    private static Document scalarValue(ValidatedQuery plan, String name) {
        // A sampled field can have a different shape in another document or after schema discovery.
        return new Document("$cond", java.util.Arrays.asList(scalarType(plan, name), "$" + path(plan, name), null));
    }

    private static Document scalarType(ValidatedQuery plan, String name) {
        var types = switch (plan.field(name).field().dataType()) {
            case "INTEGER" -> List.of("int", "long");
            case "DECIMAL", "NUMBER" -> List.of("int", "long", "double", "decimal");
            case "STRING" -> List.of("string");
            case "BOOLEAN" -> List.of("bool");
            case "DATE", "DATETIME" -> List.of("date");
            case "OBJECT_ID" -> List.of("objectId");
            default -> throw new IllegalStateException("Unsupported MongoDB scalar type");
        };
        return hasType(path(plan, name), types);
    }

    private static Document hasType(String field, List<String> types) {
        return new Document("$in", List.of(new Document("$type", "$" + field), types));
    }

    private static String path(ValidatedQuery plan, String name) {
        var field = plan.field(name);
        return field.joinIndex() < 0 ? field.field().name() :
                TEMP + "join" + field.joinIndex() + "." + field.field().name();
    }

    static String outputKey(int index) {
        return TEMP + "field" + index;
    }
}
