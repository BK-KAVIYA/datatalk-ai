package ai.datatalk.ai;

import ai.datatalk.mcp.DatabaseMcpClient;
import ai.datatalk.mcp.McpGatewayException;
import ai.datatalk.shared.QueryResult;
import ai.datatalk.shared.Schema;
import ai.datatalk.shared.Uql;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AnalyticsServiceTest {
    @Test
    void rejectsMalformedModelOutputAndExecutesOnlyValidatedPlan() throws Exception {
        var fixture = new Fixture("invalid json", """
            {"query":{"version":"1.0","source":"customers","operation":"COUNT"},"clarification":null}
            """);
        var progress = new ArrayList<String>();
        var response = fixture.service.ask("workspace", "connection", "How many customers?",
            null, List.of(), Map.of(), event -> progress.add(event.stage()));
        assertEquals(2, response.attempts());
        assertEquals(30, response.result().rows().getFirst().get("count"));
        assertTrue(progress.contains("QUERY_EXECUTING"));
        var callOrder = inOrder(fixture.session);
        callOrder.verify(fixture.session).validate(eq("connection"), any(Uql.class));
        callOrder.verify(fixture.session).execute(eq("connection"), any(Uql.class));
        assertEquals(20, response.promptTokens());
        assertTrue(fixture.formats.getFirst().isObject());
        assertEquals("json", fixture.formats.getLast().textValue());
        assertTrue(fixture.prompts.getLast().getSystemMessage().getText().contains("The response JSON schema is"));
    }

    @Test
    void returnsClarificationWithoutExecutingAnyQuery() throws Exception {
        var fixture = new Fixture("""
            {"query":null,"clarification":"Which period should I use?"}
            """);
        var response = fixture.service.ask("workspace", "connection", "How many recently?",
            null, List.of(), Map.of(), ignored -> {});
        assertEquals("Which period should I use?", response.clarification());
        assertNull(response.result());
        verify(fixture.session, never()).execute(anyString(), any());
        verify(fixture.session, never()).validate(anyString(), any());
    }

    @Test
    void rejectsUnknownFieldsAndNumericEnums() throws Exception {
        var fixture = new Fixture("""
            {"query":{"version":"1.0","source":"customers","operation":0},"clarification":null}
            """, """
            {"query":{"version":"1.0","source":"customers","operation":"COUNT","unexpected":true},"clarification":null}
            """);
        var failure = assertThrows(AnalyticsException.class, () -> fixture.service.ask("workspace", "connection",
            "How many customers?", null, List.of(), Map.of(), ignored -> {}));
        assertEquals("INVALID_MODEL_RESPONSE", failure.code());
        verify(fixture.session, never()).execute(anyString(), any());
    }

    @Test
    void revisesAnInventedFieldWithoutExecutingTheRejectedPlan() throws Exception {
        var fixture = new Fixture("""
            {"query":{"version":"1.0","source":"customers","operation":"SELECT","fields":["imaginary"]},"clarification":null}
            """, """
            {"query":{"version":"1.0","source":"customers","operation":"COUNT"},"clarification":null}
            """);
        doThrow(new McpGatewayException("INVALID_QUERY", "The field is unavailable."))
            .when(fixture.session).validate(eq("connection"), argThat(query -> query.fields().contains("imaginary")));
        var result = fixture.service.ask("workspace", "connection", "How many customers?",
            null, List.of(), Map.of(), ignored -> {});
        assertEquals(2, result.attempts());
        verify(fixture.session, never()).execute(eq("connection"), argThat(query -> query.fields().contains("imaginary")));
        assertTrue(fixture.prompts.getLast().getUserMessage().getText().contains("The field is unavailable."));
        assertEquals("json", fixture.formats.getLast().textValue());
    }

    @Test
    void streamsOnlyModelSummaryDeltasAndKeepsValidatedData() throws Exception {
        var fixture = new Fixture(true, """
            {"query":{"version":"1.0","source":"customers","operation":"COUNT"},"clarification":null}
            """, "There are 30 customers.");
        var deltas = new ArrayList<String>();
        var result = fixture.service.ask("workspace", "connection", "How many customers?",
            null, List.of(), Map.of(), event -> {
                if (event.delta() != null) {
                    deltas.add(event.delta());
                }
            });
        assertEquals(List.of("The query returned count = 30.", "\n\n", "There are ", "30 customers."), deltas);
        assertEquals(String.join("", deltas), result.summary());
    }

    private static final class Fixture {
        private final DatabaseMcpClient.Session session = mock(DatabaseMcpClient.Session.class);
        private final List<Prompt> prompts = new ArrayList<>();
        private final List<JsonNode> formats = new ArrayList<>();
        private final AnalyticsService service;

        Fixture(String... responses) throws Exception {
            this(false, responses);
        }

        Fixture(boolean modelSummaries, String... responses) throws Exception {
            var mcp = mock(DatabaseMcpClient.class);
            when(mcp.withSession(eq("workspace"), any())).thenAnswer(invocation ->
                invocation.<Function<DatabaseMcpClient.Session, ?>>getArgument(1).apply(session));
            when(session.discover("connection", false)).thenReturn(new Schema("connection", List.of(
                new Schema.Entity("customers", "TABLE", List.of(new Schema.Field("id", "INTEGER", false)), List.of()))));
            when(session.execute(eq("connection"), any())).thenReturn(
                new QueryResult(List.of("count"), List.of(Map.of("count", 30)), "SELECT COUNT(*)", 5, false));
            var outputs = new ArrayDeque<>(List.of(responses));
            var provider = new ModelProvider() {
                public String defaultModel() { return "gemma4:26b"; }
                public List<String> availableModels() { return List.of(defaultModel()); }
                public Completion generate(Prompt prompt, String model, JsonNode format, Consumer<String> delta) {
                    prompts.add(prompt);
                    formats.add(format);
                    String response = outputs.removeFirst();
                    if (format == null) {
                        assertTrue(modelSummaries);
                        delta.accept(response.substring(0, 10));
                        delta.accept(response.substring(10));
                    } else {
                        delta.accept(response);
                    }
                    return new Completion(response, 10, 2);
                }
            };
            service = new AnalyticsService(provider, mcp, new ObjectMapper(), new SimpleMeterRegistry(),
                1, 2, modelSummaries, "Asia/Colombo");
        }
    }
}
