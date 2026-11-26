package ai.datatalk.ai;

import ai.datatalk.shared.Schema;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SchemaQuestionsTest {
    private static final Schema SCHEMA = new Schema("c1", List.of(
        new Schema.Entity("orders", "TABLE", List.of(new Schema.Field("id", "INTEGER", false),
            new Schema.Field("customer_id", "INTEGER", false), new Schema.Field("total_amount", "DECIMAL", true)),
            List.of(new Schema.Relationship("customer_id", "customers", "id"))),
        new Schema.Entity("customers", "TABLE", List.of(new Schema.Field("id", "INTEGER", false),
            new Schema.Field("name", "STRING", false)), List.of()),
        new Schema.Entity("order_items", "TABLE", List.of(new Schema.Field("order_id", "INTEGER", false)), List.of())));

    @Test
    void listsTablesForStructureQuestionsEvenWithTypos() {
        for (String question : List.of("what are the table avaialble", "Which tables do I have?", "list collections",
            "how many tables are there", "show me the schema", "I want to know avilable tables in the database",
            "can you check available tables", "hy what are the table available in this db",
            "can you tell me what are the available connections?")) {
            String answer = SchemaQuestions.answer(question, SCHEMA);
            assertNotNull(answer, question);
            assertTrue(answer.contains("3 tables"), answer);
            assertTrue(answer.contains("**order_items**"), answer);
        }
    }

    @Test
    void describesTheMentionedEntityPreferringTheLongestName() {
        String answer = SchemaQuestions.answer("What columns does the order items table have?", SCHEMA);
        assertNotNull(answer);
        assertTrue(answer.startsWith("The **order_items** table"), answer);

        String orders = SchemaQuestions.answer("describe orders", SCHEMA);
        assertTrue(orders.contains("**total_amount** — decimal, optional"), orders);
        assertTrue(orders.contains("customer_id** → customers.id"), orders);
        assertTrue(SchemaQuestions.answer("what fields are in the customer table", SCHEMA).contains("**customers**"));
    }

    @Test
    void leavesDataQuestionsToThePlanner() {
        for (String question : List.of("How many customers are there?", "show orders by month",
            "What is the total of the total_amount field in orders?", "list all customers",
            "Which customers have the most orders?", "show me the orders table")) {
            assertNull(SchemaQuestions.answer(question, SCHEMA), question);
        }
    }

    @Test
    void turnsPlainDetailsRequestsIntoASelectOfEveryField() {
        for (String question : List.of("ok show me product details", "I need details about products", "list all products",
            "show me the products table", "yes all the product details")) {
            var query = SchemaQuestions.recordsRequest(question, CATALOG, null);
            assertNotNull(query, question);
            assertEquals("products", query.source(), question);
            assertEquals(ai.datatalk.shared.Uql.Operation.SELECT, query.operation());
            assertEquals(List.of("id", "name", "unit_price"), query.fields());
            assertEquals(100, query.limit());
        }
        var items = SchemaQuestions.recordsRequest("show order items", CATALOG, null);
        assertEquals("order_items", items.source());
    }

    @Test
    void shortRepliesUseThePreviousTurnsEntity() {
        var afterClarification = new AnalyticsService.ContextTurn("ok show me product details",
            "Which product details would you like to see?", null);
        assertEquals("products", SchemaQuestions.recordsRequest("all the details", CATALOG, afterClarification).source());
        assertNull(SchemaQuestions.recordsRequest("all the details", CATALOG, null));
    }

    @Test
    void leavesFilteredOrCalculatedRequestsToTheModel() {
        for (String question : List.of("show products in category 3", "top 3 cheapest products", "How many products?",
            "show products and orders", "this is not product details this is about the customers", "products")) {
            assertNull(SchemaQuestions.recordsRequest(question, CATALOG, null), question);
        }
    }

    private static final Schema CATALOG = new Schema("c2", List.of(
        new Schema.Entity("products", "TABLE", List.of(new Schema.Field("id", "INTEGER", false),
            new Schema.Field("name", "STRING", false), new Schema.Field("unit_price", "DECIMAL", false),
            new Schema.Field("attributes", "OBJECT", true)), List.of()),
        new Schema.Entity("orders", "TABLE", List.of(new Schema.Field("id", "INTEGER", false)), List.of()),
        new Schema.Entity("order_items", "TABLE", List.of(new Schema.Field("order_id", "INTEGER", false)), List.of())));

    @Test
    void drawsAnErDiagramOfTheWholeSchemaOrAroundNamedTables() throws Exception {
        for (String question : List.of("ok create er diagram based on the database", "show me the ERD",
            "entity relationship diagram please", "draw the schema", "what does the data model look like")) {
            String answer = SchemaQuestions.answer(question, SCHEMA);
            assertNotNull(answer, question);
            assertTrue(answer.contains("```datatalk-erd\n"), answer);
            var payload = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                answer.substring(answer.indexOf("{"), answer.lastIndexOf("}") + 1));
            assertEquals(3, payload.path("entities").size());
            assertEquals("orders", payload.path("relationships").get(0).path("from").asText());
            assertEquals("customers", payload.path("relationships").get(0).path("to").asText());
            assertTrue(payload.path("entities").get(0).path("fields").get(0).path("pk").asBoolean());
        }
        String around = SchemaQuestions.answer("er diagram for customers", SCHEMA);
        assertTrue(around.contains("around customers: 2 tables and 1 relationship"), around);
    }

    @Test
    void chartRequestsAreNotDiagrams() {
        assertNull(SchemaQuestions.answer("draw a pie chart of orders by customer", SCHEMA));
        assertNull(SchemaQuestions.answer("visualize revenue by month", SCHEMA));
    }
}
