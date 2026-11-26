package ai.datatalk.mcp.database;

import ai.datatalk.mcp.McpSettings;
import ai.datatalk.shared.Schema;
import ai.datatalk.shared.Uql;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class QueryCompilerTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final QueryValidator validator = new QueryValidator(new McpSettings(
            "0123456789abcdef0123456789abcdef", "", 1000, 65536, 100, 2, 2, 30, ""));
    private final Schema schema = new Schema("sales", List.of(new Schema.Entity("orders", "TABLE",
            List.of(new Schema.Field("customer", "STRING", true), new Schema.Field("value", "DECIMAL", false)),
            List.of())));

    @Test
    void bindsMySqlFilterValuesAndFetchesOnlyOneExtraRow() throws Exception {
        Uql query = mapper.readValue("""
                {"version":"1.0","source":"orders","operation":"SELECT","fields":["customer"],
                 "filters":[{"field":"customer","operator":"CONTAINS","value":"A_B%"}],"limit":5}
                """, Uql.class);
        var statement = new SqlCompiler().compile(validator.validate(schema, query));
        assertThat(statement.sql()).contains("LIKE ? ESCAPE", "LIMIT ? OFFSET ?").doesNotContain("A_B%");
        assertThat(statement.parameters()).containsExactly("%A!_B!%%", 6, 0);
    }

    @Test
    void compilesMongoAggregateAndRedactsPreviewValues() throws Exception {
        Uql query = mapper.readValue("""
                {"version":"1.0","source":"orders","operation":"AGGREGATE","dimensions":["customer"],
                 "metrics":[{"field":"value","function":"SUM","alias":"total"}],
                 "filters":[{"field":"customer","operator":"EQ","value":"Acme"}],
                 "sort":[{"field":"total","direction":"DESC"}],"limit":3}
                """, Uql.class);
        var plan = validator.validate(schema, query);
        var actual = new MongoCompiler().compile(plan, false);
        var preview = new MongoCompiler().compile(plan, true);
        assertThat(actual.stream().map(stage -> stage.keySet().iterator().next()).toList())
                .containsExactly("$match", "$group", "$project", "$sort", "$limit");
        assertThat(actual.getFirst().toJson()).contains("Acme");
        assertThat(preview.getFirst().toJson()).doesNotContain("Acme");
    }

    @Test
    void rejectsMissingFieldsAndTypeMismatches() throws Exception {
        Uql invalidField = mapper.readValue("""
                {"version":"1.0","source":"orders","operation":"SELECT","fields":["missing"]}
                """, Uql.class);
        Uql invalidValue = mapper.readValue("""
                {"version":"1.0","source":"orders","operation":"COUNT",
                 "filters":[{"field":"value","operator":"GTE","value":"ten"}]}
                """, Uql.class);
        assertThatThrownBy(() -> validator.validate(schema, invalidField)).isInstanceOf(DatabaseFailure.class);
        assertThatThrownBy(() -> validator.validate(schema, invalidValue)).isInstanceOf(DatabaseFailure.class);
    }

    private final Schema sales = new Schema("sales", List.of(
            new Schema.Entity("orders", "TABLE", List.of(new Schema.Field("id", "INTEGER", false),
                    new Schema.Field("customer_id", "INTEGER", false)),
                    List.of(new Schema.Relationship("customer_id", "customers", "id"))),
            new Schema.Entity("customers", "TABLE", List.of(new Schema.Field("id", "INTEGER", false),
                    new Schema.Field("name", "STRING", false), new Schema.Field("region", "STRING", true)), List.of())));

    @Test
    void ranksCustomersByOrderCountFromTheReferencingSide() throws Exception {
        Uql query = mapper.readValue("""
                {"version":"1.0","source":"orders","operation":"AGGREGATE",
                 "dimensions":["customer_id","customers.name","customers.region"],
                 "metrics":[{"field":"*","function":"COUNT","alias":"order_count"}],
                 "joins":[{"field":"customer_id","targetEntity":"customers","targetField":"id"}],
                 "sort":[{"field":"order_count","direction":"DESC"}],"limit":3}
                """, Uql.class);
        var statement = new SqlCompiler().compile(validator.validate(sales, query));
        assertThat(statement.sql()).contains("JOIN", "GROUP BY", "ORDER BY", "DESC");
    }

    @Test
    void explainsHowToFixReversedJoinsAndCountsInSelect() throws Exception {
        Uql reversed = mapper.readValue("""
                {"version":"1.0","source":"customers","operation":"SELECT","fields":["name"],
                 "joins":[{"field":"id","targetEntity":"orders","targetField":"customer_id"}]}
                """, Uql.class);
        assertThatThrownBy(() -> validator.validate(sales, reversed))
                .hasMessageContaining("Use orders as the source and join customer_id -> customers.id");
        Uql countInSelect = mapper.readValue("""
                {"version":"1.0","source":"orders","operation":"SELECT",
                 "metrics":[{"field":"*","function":"COUNT","alias":"order_count"}]}
                """, Uql.class);
        assertThatThrownBy(() -> validator.validate(sales, countInSelect)).hasMessageContaining("Use operation AGGREGATE");
        Uql unknownField = mapper.readValue("""
                {"version":"1.0","source":"customers","operation":"SELECT","fields":["email"]}
                """, Uql.class);
        assertThatThrownBy(() -> validator.validate(sales, unknownField)).hasMessageContaining("Available fields: id, name, region");
    }
}
