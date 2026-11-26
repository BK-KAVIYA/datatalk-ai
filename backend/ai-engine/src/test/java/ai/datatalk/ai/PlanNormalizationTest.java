package ai.datatalk.ai;

import ai.datatalk.shared.Schema;
import ai.datatalk.shared.Uql;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PlanNormalizationTest {
    private static final Schema SCHEMA = new Schema("c", List.of(
        new Schema.Entity("products", "TABLE", List.of(new Schema.Field("id", "INTEGER", false),
            new Schema.Field("name", "STRING", false), new Schema.Field("category_id", "INTEGER", false),
            new Schema.Field("tags", "ARRAY", true)),
            List.of(new Schema.Relationship("category_id", "categories", "id"))),
        new Schema.Entity("categories", "TABLE", List.of(new Schema.Field("id", "INTEGER", false),
            new Schema.Field("name", "STRING", false)), List.of())));

    private static final Uql.Join CATEGORY = new Uql.Join("category_id", "categories", "id");

    @Test
    void fillsEveryScalarFieldForASelectWithoutFields() {
        var plan = new Uql("1.0", "products", Uql.Operation.SELECT, null, null, null, null, null, 100, null, null, null,
            List.of(CATEGORY));
        assertEquals(List.of("id", "name", "category_id", "categories.name"), AnalyticsService.normalize(plan, SCHEMA).fields());
    }

    @Test
    void stripsTheSourcePrefixFromItsOwnFieldsOnly() {
        var plan = new Uql("1.0", "products", Uql.Operation.SELECT, List.of("products.id", "products.name", "categories.name"),
            null, null, null, List.of(new Uql.Sort("products.name", Uql.Direction.ASC)), 10, null, null, null, List.of(CATEGORY));
        var normalized = AnalyticsService.normalize(plan, SCHEMA);
        assertEquals(List.of("id", "name", "categories.name"), normalized.fields());
        assertEquals("name", normalized.sort().getFirst().field());
    }
}
