package ai.datatalk.app;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

import ai.datatalk.ai.AnalyticsResult;
import ai.datatalk.ai.AnalyticsService.ContextTurn;
import ai.datatalk.shared.Uql;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.annotation.Id;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

@Service
public class WorkspaceStore {
    private static final Logger log = LoggerFactory.getLogger(WorkspaceStore.class);
    private static final String CONVERSATIONS = "conversations";
    private static final String QUERIES = "queryExecutions";
    static final String SAVED = "savedQueries";
    private static final String GLOSSARY = "businessGlossary";
    static final String METRICS = "businessMetrics";
    private static final String AUDIT = "auditLogs";
    private static final Duration HISTORY_RETENTION = Duration.ofDays(30);
    private static final Duration AUDIT_RETENTION = Duration.ofDays(90);
    private final MongoTemplate mongo;
    private final ObjectMapper mapper;

    WorkspaceStore(MongoTemplate mongo, ObjectMapper mapper) {
        this.mongo = mongo;
        this.mapper = mapper;
    }

    public Conversation conversation(AuthenticatedUser actor, String id) {
        ConversationMetadata metadata = conversationMetadata(actor, id);
        var history = mongo.find(query(owned(actor).and("conversationId").is(id).and("expiresAt").gt(Instant.now()))
            .with(Sort.by(Sort.Direction.DESC, "createdAt", "_id")).limit(50), StoredExecution.class, QUERIES);
        var messages = history.stream().sorted(Comparator.comparing(StoredExecution::createdAt)).flatMap(entry -> Stream.of(
            new Message("user", entry.question(), null, entry.createdAt()),
            new Message("assistant", entry.summary(), entry.queryJson() == null ? null : entry.id(), entry.createdAt())
        )).toList();
        return new Conversation(metadata.id(), metadata.title(), metadata.connectionId(), metadata.model(),
            metadata.createdAt(), metadata.updatedAt(), messages);
    }

    public List<ContextTurn> context(AuthenticatedUser actor, String conversationId, String connectionId) {
        conversationMetadata(actor, conversationId);
        return mongo.find(query(owned(actor).and("conversationId").is(conversationId).and("connectionId").is(connectionId)
            .and("expiresAt").gt(Instant.now()))
            .with(Sort.by(Sort.Direction.DESC, "createdAt", "_id")).limit(5), StoredExecution.class, QUERIES)
            .stream().sorted(Comparator.comparing(StoredExecution::createdAt))
            .map(turn -> new ContextTurn(turn.question(), turn.queryJson() == null ? turn.summary() : null,
                parse(turn.queryJson(), Uql.class))).toList();
    }

    public QueryArtifact record(AuthenticatedUser actor, String conversationId, String connectionId, String question,
                                AnalyticsResult result) {
        var conversation = conversationMetadata(actor, conversationId);
        Instant now = Instant.now();
        var resultSet = result.result();
        var stored = new StoredExecution(id(), actor.workspaceId(), actor.id(), conversationId, connectionId, question,
            result.summary(), result.model(), encode(result.query()), encode(result.chart()),
            resultSet == null ? 0 : resultSet.rows().size(), resultSet != null && resultSet.truncated(),
            result.durationMs(), now, now.plus(HISTORY_RETENTION));
        Update update = new Update().set("connectionId", connectionId).set("model", result.model()).set("updatedAt", now);
        if (conversation.title().equals("New conversation")) {
            update.set("title", question.length() > 70 ? question.substring(0, 70).strip() : question);
        }
        if (mongo.updateFirst(query(owned(actor).and("_id").is(conversationId)), update, CONVERSATIONS).getMatchedCount() != 1) {
            throw ApiException.notFound("This conversation no longer exists.");
        }
        mongo.insert(stored, QUERIES);
        return artifact(stored);
    }

    public Map<String, String> terms(AuthenticatedUser actor) {
        Map<String, String> result = new LinkedHashMap<>();
        glossary(actor, 0, 40).forEach(term -> result.put(term.name(), term.definition()));
        return result;
    }

    List<ConversationMetadata> conversations(AuthenticatedUser actor, String search, int page, int size) {
        Criteria filter = owned(actor);
        if (search != null && !search.isBlank()) {
            if (search.length() > 120) {
                throw ApiException.badRequest("INVALID_SEARCH", "Enter up to 120 characters to search conversation titles.");
            }
            filter.and("title").regex(Pattern.compile(Pattern.quote(search.strip()), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE));
        }
        return mongo.find(paginate(query(filter), "updatedAt", page, size), ConversationMetadata.class, CONVERSATIONS);
    }

    ConversationMetadata createConversation(AuthenticatedUser actor, ConversationInput input) {
        Instant now = Instant.now();
        return mongo.insert(new ConversationMetadata(id(), actor.workspaceId(), actor.id(), title(input.title()),
            input.connectionId(), input.model(), now, now), CONVERSATIONS);
    }

    ConversationMetadata updateConversation(AuthenticatedUser actor, String id, ConversationInput input) {
        Update update = new Update().set("updatedAt", Instant.now());
        if (input.title() != null) {
            update.set("title", title(input.title()));
        }
        if (input.connectionId() != null) {
            update.set("connectionId", input.connectionId());
        }
        if (input.model() != null) {
            update.set("model", input.model());
        }
        var updated = mongo.findAndModify(query(owned(actor).and("_id").is(id)), update,
            FindAndModifyOptions.options().returnNew(true), ConversationMetadata.class, CONVERSATIONS);
        if (updated == null) {
            throw ApiException.notFound("This conversation does not exist.");
        }
        return updated;
    }

    void deleteConversation(AuthenticatedUser actor, String id) {
        if (mongo.remove(query(owned(actor).and("_id").is(id)), CONVERSATIONS).getDeletedCount() == 0) {
            throw ApiException.notFound("This conversation does not exist.");
        }
    }

    List<QueryArtifact> history(AuthenticatedUser actor, int page, int size) {
        Query conditions = query(owned(actor).and("queryJson").ne(null).and("expiresAt").gt(Instant.now()));
        return mongo.find(paginate(conditions, "createdAt", page, size), StoredExecution.class, QUERIES)
            .stream().map(this::artifact).toList();
    }

    QueryArtifact queryRun(AuthenticatedUser actor, String id) {
        var result = mongo.findOne(query(owned(actor).and("_id").is(id).and("queryJson").ne(null)
            .and("expiresAt").gt(Instant.now())), StoredExecution.class, QUERIES);
        if (result == null) {
            throw ApiException.notFound("This query execution does not exist or has expired.");
        }
        return artifact(result);
    }

    List<SavedQueryView> saved(AuthenticatedUser actor, int page, int size) {
        return mongo.find(paginate(query(owned(actor)), "createdAt", page, size), SavedQuery.class, SAVED)
            .stream().map(this::view).toList();
    }

    SavedQueryView save(AuthenticatedUser actor, String queryId, String title) {
        actor.requireAnalyst();
        QueryArtifact plan = queryRun(actor, queryId);
        return view(mongo.insert(new SavedQuery(id(), actor.workspaceId(), actor.id(), queryId,
            displayTitle(title, plan.question()), plan.connectionId(), encode(plan.query()), encode(plan.chart()),
            Instant.now()), SAVED));
    }

    SavedQueryView savedPlan(AuthenticatedUser actor, String id) {
        return view(findDocument(query(owned(actor).and("_id").is(id)), SavedQuery.class, SAVED, "This saved query does not exist."));
    }

    SavedQueryView dashboardPlan(AuthenticatedUser actor, String id) {
        return view(findDocument(query(where("workspaceId").is(actor.workspaceId()).and("_id").is(id)),
            SavedQuery.class, SAVED, "This dashboard's saved query does not exist."));
    }

    void deleteSaved(AuthenticatedUser actor, String id) {
        actor.requireAnalyst();
        if (mongo.exists(query(where("workspaceId").is(actor.workspaceId()).and("widgets.savedQueryId").is(id)), "dashboards")) {
            throw ApiException.conflict("Remove dashboard widgets that use this saved query before deleting it.");
        }
        if (mongo.remove(query(owned(actor).and("_id").is(id)), SAVED).getDeletedCount() == 0) {
            throw ApiException.notFound("This saved query does not exist.");
        }
    }

    List<Term> glossary(AuthenticatedUser actor, int page, int size) {
        return mongo.find(paginate(query(where("workspaceId").is(actor.workspaceId())), "createdAt", page, size),
            Term.class, GLOSSARY);
    }

    Term addTerm(AuthenticatedUser actor, String name, String definition) {
        actor.requireAdmin();
        try {
            var term = mongo.insert(new Term(id(), actor.workspaceId(), name.strip(), name.strip().toLowerCase(Locale.ROOT),
                definition.strip(), Instant.now()), GLOSSARY);
            audit(actor, "GLOSSARY_CREATED", null, true, 0);
            return term;
        } catch (DuplicateKeyException error) {
            throw ApiException.conflict("A glossary entry with this name already exists.");
        }
    }

    void deleteTerm(AuthenticatedUser actor, String id) {
        actor.requireAdmin();
        if (mongo.remove(query(where("workspaceId").is(actor.workspaceId()).and("_id").is(id)), GLOSSARY).getDeletedCount() == 0) {
            throw ApiException.notFound("This glossary entry does not exist.");
        }
        audit(actor, "GLOSSARY_DELETED", null, true, 0);
    }

    public void audit(AuthenticatedUser actor, String operation, String connectionId, boolean success, long durationMs) {
        Instant now = Instant.now();
        var entry = new AuditEntry(id(), actor == null ? null : actor.workspaceId(), actor == null ? null : actor.id(),
            operation, connectionId, MDC.get("correlationId"), success, durationMs, now, now.plus(AUDIT_RETENTION));
        log.info("audit operation={} workspace={} user={} connection={} success={} durationMs={}", operation,
            entry.workspaceId(), entry.userId(), connectionId, success, durationMs);
        try {
            mongo.insert(entry, AUDIT);
        } catch (DataAccessException failure) {
            log.warn("Audit persistence unavailable operation={} type={}", operation, failure.getClass().getSimpleName());
        }
    }

    List<AuditEntry> auditLog(AuthenticatedUser actor, int page, int size) {
        actor.requireAdmin();
        return mongo.find(paginate(query(where("workspaceId").is(actor.workspaceId()).and("expiresAt").gt(Instant.now())),
            "createdAt", page, size), AuditEntry.class, AUDIT);
    }

    ConversationMetadata conversationMetadata(AuthenticatedUser actor, String id) {
        return findDocument(query(owned(actor).and("_id").is(id)), ConversationMetadata.class, CONVERSATIONS,
            "This conversation does not exist.");
    }

    private <T> T findDocument(Query conditions, Class<T> type, String collection, String message) {
        T result = mongo.findOne(conditions, type, collection);
        if (result == null) {
            throw ApiException.notFound(message);
        }
        return result;
    }

    private QueryArtifact artifact(StoredExecution stored) {
        return new QueryArtifact(stored.id(), stored.question(), stored.summary(), stored.connectionId(), stored.model(),
            parse(stored.queryJson(), Uql.class), parse(stored.chartJson(), JsonNode.class), stored.durationMs(),
            stored.createdAt(), stored.rowCount(), stored.truncated());
    }

    private SavedQueryView view(SavedQuery query) {
        return new SavedQueryView(query.id(), query.queryId(), query.title(), query.connectionId(),
            parse(query.queryJson(), Uql.class), parse(query.chartJson(), JsonNode.class), query.createdAt());
    }

    String encode(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Unable to encode analytics metadata", error);
        }
    }

    <T> T parse(String value, Class<T> type) {
        if (value == null) {
            return null;
        }
        try {
            return mapper.readValue(value, type);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Unable to decode analytics metadata", error);
        }
    }

    static Criteria owned(AuthenticatedUser actor) {
        return where("workspaceId").is(actor.workspaceId()).and("ownerId").is(actor.id());
    }

    static Query paginate(Query conditions, String timeField, int page, int size) {
        return conditions.with(Sort.by(Sort.Direction.DESC, timeField, "_id")).skip((long) page(page) * size(size)).limit(size(size));
    }

    static int page(int page) {
        if (page < 0 || page > 100_000) {
            throw ApiException.badRequest("INVALID_PAGE", "Enter a valid page number.");
        }
        return page;
    }

    static int size(int size) {
        if (size < 1 || size > 100) {
            throw ApiException.badRequest("INVALID_PAGE_SIZE", "Page size must be between 1 and 100.");
        }
        return size;
    }

    static String id() {
        return UUID.randomUUID().toString();
    }

    private static String title(String input) {
        return displayTitle(input, "New conversation");
    }

    static String displayTitle(String input, String fallback) {
        String text = input == null || input.isBlank() ? fallback : input.strip();
        int length = text.codePointCount(0, text.length());
        return length > 120 ? text.substring(0, text.offsetByCodePoints(0, 120)) : text;
    }

    public record Conversation(String id, String title, String connectionId, String model, Instant createdAt,
                               Instant updatedAt, List<Message> messages) {}
    public record Message(String role, String content, String queryId, Instant createdAt) {}
    record ConversationMetadata(@Id String id, @com.fasterxml.jackson.annotation.JsonIgnore String workspaceId,
                                @com.fasterxml.jackson.annotation.JsonIgnore String ownerId,
                                String title, String connectionId, String model, Instant createdAt, Instant updatedAt) {}
    record ConversationInput(@jakarta.validation.constraints.Size(max = 120) String title,
                             @jakarta.validation.constraints.Size(max = 100) String connectionId,
                             @jakarta.validation.constraints.Size(max = 128) String model) {}
    public record QueryArtifact(String id, String question, String summary, String connectionId, String model,
                                Uql query, JsonNode chart, long durationMs, Instant createdAt, int rowCount, boolean truncated) {}
    private record StoredExecution(@Id String id, String workspaceId, String ownerId, String conversationId, String connectionId,
                                   String question, String summary, String model, String queryJson, String chartJson,
                                   int rowCount, boolean truncated, long durationMs, Instant createdAt, Instant expiresAt) {}
    private record SavedQuery(@Id String id, String workspaceId, String ownerId, String queryId, String title, String connectionId,
                              String queryJson, String chartJson, Instant createdAt) {}
    record SavedQueryView(String id, String queryId, String title, String connectionId, Uql query, JsonNode chart, Instant createdAt) {}
    record Term(@Id String id, @com.fasterxml.jackson.annotation.JsonIgnore String workspaceId, String name,
                @com.fasterxml.jackson.annotation.JsonIgnore String nameKey, String definition, Instant createdAt) {}
    record AuditEntry(@Id String id, String workspaceId, String userId, String operation, String connectionId, String correlationId,
                      boolean success, long durationMs, Instant createdAt, Instant expiresAt) {}
}
