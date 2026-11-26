package ai.datatalk.ai;

import ai.datatalk.shared.Schema;
import ai.datatalk.shared.Uql;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Answers questions about the database structure ("what tables are there?", "what columns does orders have?")
 * straight from the authorized schema. These cannot be expressed as a data query, so sending them to the
 * planner only produces a clarification.
 */
final class SchemaQuestions {
    private static final Pattern ASKS = Pattern.compile(
        "\\b(what|which|list|show|display|available|describe|tell|give|have|has|exist|exists|there|how many|names?"
            + "|know|see|check|find|get|need|want|view|look|explore)\\b");
    private static final Pattern ENTITY_WORDS = Pattern.compile(
        "\\b(tables?|collections?|entities|entity|schema|datasets?|views?|databases?|db|connections?)\\b");
    private static final Pattern DIAGRAM = Pattern.compile(
        "\\b(e-?r ?d|erd|er diagram|e-r diagram|entity[- ]relationship|relationship diagram|schema diagram|database diagram"
            + "|data ?model|diagram|(draw|visuali[sz]e|map) (the |my |this )?(schema|database|db|tables|table relationships|relationships))\\b");
    /** Code fence language the chat renders as an interactive ER diagram. */
    static final String DIAGRAM_FENCE = "datatalk-erd";
    private static final int MAX_DIAGRAM_ENTITIES = 40;
    private static final int MAX_DIAGRAM_FIELDS = 25;
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private static final Pattern CONNECTION_WORDS = Pattern.compile("\\bconnections?\\b");
    private static final Pattern FIELD_WORDS = Pattern.compile("\\b(columns?|fields?|attributes?|structure|properties)\\b");
    private static final Pattern DESCRIBE = Pattern.compile("\\b(describe|structure of|schema of|schema for)\\b");
    /** Wording that asks for values computed from the data, which the query planner should handle. */
    private static final Pattern ANALYTIC = Pattern.compile(
        "\\b(total|sum|average|avg|mean|top|most|least|highest|lowest|maximum|minimum|max|min|trend|per|by|group|grouped|distribution|count of|value of|values of)\\b");
    private static final int MAX_FIELDS_LISTED = 60;
    private static final int MAX_FIELD_NAMES_PER_ENTITY = 12;
    private static final int MAX_SELECTED_FIELDS = 40;
    private static final int RECORD_LIMIT = 100;
    private static final Set<String> SCALARS = Set.of(
        "INTEGER", "DECIMAL", "NUMBER", "STRING", "BOOLEAN", "DATE", "DATETIME", "OBJECT_ID");
    /** Words that carry no condition, so a question made only of these plus an entity name means "show its records". */
    private static final Set<String> RECORD_FILLER = Set.of(
        "i", "me", "my", "we", "us", "need", "want", "would", "like", "to", "see", "show", "give", "get", "list", "display",
        "view", "all", "the", "a", "an", "of", "about", "on", "for", "detail", "details", "information", "info", "data",
        "record", "records", "row", "rows", "everything", "every", "entire", "full", "complete", "please", "can", "could",
        "you", "ok", "okay", "yes", "yeah", "sure", "so", "just", "then", "now", "them", "it", "its", "their", "table",
        "collection", "entries", "entry", "more", "let", "lets", "let's", "and", "is", "are", "what", "there", "any",
        "from", "fetch", "pull", "return", "provide", "tell", "available", "each", "fields", "columns", "with");

    private SchemaQuestions() {}

    /**
     * Builds a query for plain "show me the product details" requests: one entity, all of its fields, no conditions.
     * A short reply such as "all the details" uses the entity from the previous turn. Returns null otherwise, so
     * anything with a filter, sort or calculation still goes to the model.
     */
    static Uql recordsRequest(String question, Schema schema, AnalyticsService.ContextTurn previous) {
        String text = question.toLowerCase(Locale.ROOT).replace('_', ' ');
        List<Schema.Entity> named = schema.entities().stream()
            .filter(entity -> names(entity).stream().anyMatch(name -> Pattern.compile("\\b" + Pattern.quote(name) + "\\b")
                .matcher(text).find()))
            .toList();
        // "order items" also matches "orders"; keep only names not contained in a longer matched name.
        List<Schema.Entity> entities = named.stream().filter(entity -> named.stream().noneMatch(other -> other != entity
            && other.name().length() > entity.name().length()
            && other.name().replace('_', ' ').contains(singular(entity.name().replace('_', ' '))))).toList();
        if (entities.size() > 1) {
            return null;
        }
        String remainder = text;
        for (Schema.Entity entity : entities) {
            for (String name : names(entity)) {
                remainder = remainder.replaceAll("\\b" + Pattern.quote(name) + "\\b", " ");
            }
        }
        boolean onlyFiller = Arrays.stream(remainder.split("[^\\p{L}\\p{N}']+")).filter(word -> !word.isBlank())
            .allMatch(RECORD_FILLER::contains);
        if (!onlyFiller) {
            return null;
        }
        boolean asksForRecords = Pattern.compile("\\b(details?|information|info|data|records?|rows?|everything|show|list|display|view|see|all)\\b")
            .matcher(text).find();
        Schema.Entity target = entities.isEmpty() ? previousEntity(previous, schema) : entities.getFirst();
        if (target == null || !asksForRecords) {
            return null;
        }
        List<String> fields = target.fields().stream().filter(field -> SCALARS.contains(field.dataType()))
            .map(Schema.Field::name).limit(MAX_SELECTED_FIELDS).toList();
        if (fields.isEmpty()) {
            return null;
        }
        return new Uql("1.0", target.name(), Uql.Operation.SELECT, fields, null, null, null, null, RECORD_LIMIT, 0,
            null, null, null);
    }

    /** The entity the previous turn was about: its query source, or the single entity its question named. */
    private static Schema.Entity previousEntity(AnalyticsService.ContextTurn previous, Schema schema) {
        if (previous == null) {
            return null;
        }
        if (previous.query() == null) {
            String text = previous.question().toLowerCase(Locale.ROOT);
            List<Schema.Entity> named = schema.entities().stream()
                .filter(entity -> names(entity).stream().anyMatch(name -> Pattern.compile("\\b" + Pattern.quote(name) + "\\b")
                    .matcher(text.replace('_', ' ')).find())).toList();
            Schema.Entity longest = mentioned(text, schema.entities());
            return named.size() == 1 || (longest != null && named.stream().allMatch(entity -> entity == longest
                || longest.name().replace('_', ' ').contains(singular(entity.name().replace('_', ' '))))) ? longest : null;
        }
        return schema.entities().stream().filter(entity -> entity.name().equals(previous.query().source()))
            .findFirst().orElse(null);
    }

    private static String singular(String name) {
        return name.length() > 3 && name.endsWith("s") ? name.substring(0, name.length() - 1) : name;
    }

    /** Returns a Markdown answer, or null when the question is about the data rather than the structure. */
    static String answer(String question, Schema schema) {
        String text = question.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        if (schema.entities().isEmpty()) {
            return null;
        }
        if (DIAGRAM.matcher(text).find() && !ANALYTIC.matcher(text).find()) {
            return diagram(text, schema);
        }
        if (!ASKS.matcher(text).find()) {
            return null;
        }
        boolean entityWords = ENTITY_WORDS.matcher(text).find();
        boolean fieldWords = FIELD_WORDS.matcher(text).find();
        Schema.Entity mentioned = mentioned(text, schema.entities());

        if (mentioned != null && (fieldWords || DESCRIBE.matcher(text).find()) && !ANALYTIC.matcher(text).find()) {
            return describe(mentioned);
        }
        if (mentioned == null && entityWords) {
            String answer = list(schema.entities(), fieldWords);
            return CONNECTION_WORDS.matcher(text).find()
                ? "This chat uses the connection selected above; choose another there to switch databases. " + answer
                : answer;
        }
        if (mentioned == null && fieldWords) {
            return list(schema.entities(), true);
        }
        return null;
    }

    private static Schema.Entity mentioned(String text, List<Schema.Entity> entities) {
        String spaced = text.replace('_', ' ');
        return entities.stream()
            .filter(entity -> names(entity).stream().anyMatch(name ->
                Pattern.compile("\\b" + Pattern.quote(name) + "\\b").matcher(spaced).find()))
            .max(Comparator.comparingInt(entity -> entity.name().length()))
            .orElse(null);
    }

    private static List<String> names(Schema.Entity entity) {
        String name = entity.name().toLowerCase(Locale.ROOT).replace('_', ' ');
        if (name.length() > 3 && name.endsWith("s")) {
            return List.of(name, name.substring(0, name.length() - 1));
        }
        return List.of(name);
    }

    private static String list(List<Schema.Entity> entities, boolean withFields) {
        String noun = noun(entities);
        var lines = entities.stream().sorted(Comparator.comparing(Schema.Entity::name)).map(entity -> {
            String line = "- **" + entity.name() + "**" + (isView(entity) ? " (view)" : "") + " — "
                + entity.fields().size() + (entity.fields().size() == 1 ? " field" : " fields");
            if (withFields && !entity.fields().isEmpty()) {
                line += ": " + entity.fields().stream().limit(MAX_FIELD_NAMES_PER_ENTITY).map(Schema.Field::name)
                    .collect(Collectors.joining(", ")) + (entity.fields().size() > MAX_FIELD_NAMES_PER_ENTITY ? ", …" : "");
            }
            return line;
        }).collect(Collectors.joining("\n"));
        return "This connection has " + entities.size() + " " + noun + " you can ask about:\n\n" + lines
            + "\n\nAsk about any of them, for example “What fields does " + entities.stream()
            .map(Schema.Entity::name).sorted().findFirst().orElse("") + " have?”";
    }

    /** An ER diagram of every entity, or of the named entities and their direct neighbours. */
    private static String diagram(String text, Schema schema) {
        String spaced = text.replace('_', ' ');
        var named = schema.entities().stream().filter(entity -> names(entity).stream().anyMatch(name ->
            Pattern.compile("\\b" + Pattern.quote(name) + "\\b").matcher(spaced).find())).map(Schema.Entity::name)
            .collect(Collectors.toSet());
        var included = new java.util.LinkedHashSet<String>();
        for (Schema.Entity entity : schema.entities()) {
            boolean neighbour = entity.relationships().stream().anyMatch(link -> named.contains(link.targetEntity()))
                || schema.entities().stream().anyMatch(other -> named.contains(other.name())
                    && other.relationships().stream().anyMatch(link -> link.targetEntity().equals(entity.name())));
            if (named.isEmpty() || named.contains(entity.name()) || neighbour) {
                included.add(entity.name());
            }
        }
        var entities = schema.entities().stream().filter(entity -> included.contains(entity.name()))
            .limit(MAX_DIAGRAM_ENTITIES).toList();
        var shown = entities.stream().map(Schema.Entity::name).collect(Collectors.toSet());
        var relationships = new java.util.ArrayList<java.util.Map<String, String>>();
        var nodes = new java.util.ArrayList<java.util.Map<String, Object>>();
        for (Schema.Entity entity : entities) {
            var foreignKeys = entity.relationships().stream().map(Schema.Relationship::field).collect(Collectors.toSet());
            var primaryKey = entity.metadata() != null && entity.metadata().primaryKey() != null
                && !entity.metadata().primaryKey().isEmpty() ? entity.metadata().primaryKey()
                : entity.fields().stream().map(Schema.Field::name).filter(name -> name.equals("id") || name.equals("_id")).toList();
            var fields = entity.fields().stream().limit(MAX_DIAGRAM_FIELDS).map(field -> {
                var view = new java.util.LinkedHashMap<String, Object>();
                view.put("name", field.name());
                view.put("type", java.util.Objects.toString(field.dataType(), "UNKNOWN"));
                if (primaryKey.contains(field.name())) {
                    view.put("pk", true);
                }
                if (foreignKeys.contains(field.name())) {
                    view.put("fk", true);
                }
                return view;
            }).toList();
            var node = new java.util.LinkedHashMap<String, Object>();
            node.put("name", entity.name());
            node.put("type", entity.entityType());
            node.put("fields", fields);
            if (entity.fields().size() > MAX_DIAGRAM_FIELDS) {
                node.put("more", entity.fields().size() - MAX_DIAGRAM_FIELDS);
            }
            nodes.add(node);
            entity.relationships().stream().filter(link -> shown.contains(link.targetEntity())).forEach(link ->
                relationships.add(java.util.Map.of("from", entity.name(), "field", link.field(),
                    "to", link.targetEntity(), "toField", link.targetField())));
        }
        String payload;
        try {
            payload = JSON.writeValueAsString(java.util.Map.of("entities", nodes, "relationships", relationships));
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            return null;
        }
        String scope = named.isEmpty() ? "" : " around " + String.join(", ", named.stream().sorted().toList());
        String note = relationships.isEmpty()
            ? "No relationships are defined between these " + noun(entities) + ", so none are drawn."
              + (entities.stream().allMatch(entity -> "COLLECTION".equals(entity.entityType()))
                 ? " Administrators can add MongoDB relationships in Schema Explorer." : "")
            : "Each arrow points from a foreign key to the " + (entities.stream().allMatch(entity ->
                "COLLECTION".equals(entity.entityType())) ? "collection" : "table") + " it references.";
        return "ER diagram" + scope + ": " + entities.size() + " " + noun(entities) + " and " + relationships.size()
            + (relationships.size() == 1 ? " relationship" : " relationships") + ".\n\n```" + DIAGRAM_FENCE + "\n"
            + payload + "\n```\n\n" + note;
    }

    private static String describe(Schema.Entity entity) {
        String kind = "COLLECTION".equals(entity.entityType()) ? "collection" : isView(entity) ? "view" : "table";
        var fields = entity.fields().stream().limit(MAX_FIELDS_LISTED)
            .map(field -> "- **" + field.name() + "** — " + java.util.Objects.toString(field.dataType(), "unknown").toLowerCase(Locale.ROOT)
                + (field.nullable() ? ", optional" : ""))
            .collect(Collectors.joining("\n"));
        StringBuilder answer = new StringBuilder("The **" + entity.name() + "** " + kind + " has "
            + entity.fields().size() + (entity.fields().size() == 1 ? " field" : " fields") + ":\n\n" + fields);
        if (entity.fields().size() > MAX_FIELDS_LISTED) {
            answer.append("\n- …and ").append(entity.fields().size() - MAX_FIELDS_LISTED).append(" more");
        }
        if (!entity.relationships().isEmpty()) {
            answer.append("\n\nRelated to:\n\n").append(entity.relationships().stream()
                .map(link -> "- **" + link.field() + "** → " + link.targetEntity() + "." + link.targetField())
                .collect(Collectors.joining("\n")));
        }
        return answer.toString();
    }

    private static boolean isView(Schema.Entity entity) {
        return "VIEW".equals(entity.entityType());
    }

    private static String noun(List<Schema.Entity> entities) {
        boolean collections = entities.stream().allMatch(entity -> "COLLECTION".equals(entity.entityType()));
        return collections ? (entities.size() == 1 ? "collection" : "collections") : (entities.size() == 1 ? "table" : "tables");
    }
}
