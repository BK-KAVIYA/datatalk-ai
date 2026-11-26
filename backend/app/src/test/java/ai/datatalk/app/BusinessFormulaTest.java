package ai.datatalk.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.Test;

class BusinessFormulaTest {
    @Test
    void evaluatesDecimalArithmeticWithExplicitPrecedence() {
        var formula = BusinessFormula.parse("(profit - costs.adjustment) / assets * 100");
        assertThat(formula.fields()).containsExactlyInAnyOrder("profit", "costs.adjustment", "assets");
        assertThat(formula.evaluate(Map.of("profit", new BigDecimal("22.5"), "costs.adjustment", new BigDecimal("2.5"),
            "assets", new BigDecimal("125")))).isEqualByComparingTo("16");
    }

    @Test
    void returnsNoValueForMissingFieldsOrZeroDivisors() {
        var formula = BusinessFormula.parse("profit / assets");
        assertThat(formula.evaluate(Map.of("profit", BigDecimal.ONE))).isNull();
        assertThat(formula.evaluate(Map.of("profit", BigDecimal.ONE, "assets", BigDecimal.ZERO))).isNull();
    }

    @Test
    void rejectsFunctionCallsAndMalformedOperators() {
        assertThatThrownBy(() -> BusinessFormula.parse("Sum(profit)")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> BusinessFormula.parse("profit +")).isInstanceOf(ApiException.class);
    }
}
