package ai.datatalk.app;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class BusinessFormula {
    private static final MathContext PRECISION = MathContext.DECIMAL128;
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_.]*");
    private static final Pattern NUMBER = Pattern.compile("[0-9]+(?:\\.[0-9]+)?");
    private final Expression expression;
    private final Set<String> fields;

    private BusinessFormula(Expression expression, Set<String> fields) {
        this.expression = expression;
        this.fields = Set.copyOf(fields);
    }

    static BusinessFormula parse(String value) {
        if (value == null || value.length() > 500) {
            throw invalid();
        }
        Parser parser = new Parser(value);
        Expression result = parser.sum();
        parser.skipSpace();
        if (parser.position != value.length() || parser.fields.isEmpty() || parser.fields.size() > 12) {
            throw invalid();
        }
        return new BusinessFormula(result, parser.fields);
    }

    Set<String> fields() {
        return fields;
    }

    BigDecimal evaluate(Map<String, BigDecimal> values) {
        return expression.evaluate(values);
    }

    private static ApiException invalid() {
        return ApiException.badRequest("INVALID_FORMULA",
            "Use authorized field names, decimal constants, parentheses, and the +, -, * and / operators.");
    }

    @FunctionalInterface
    private interface Expression {
        BigDecimal evaluate(Map<String, BigDecimal> values);
    }

    private record Arithmetic(Expression left, char operator, Expression right) implements Expression {
        @Override
        public BigDecimal evaluate(Map<String, BigDecimal> values) {
            BigDecimal a = left.evaluate(values);
            BigDecimal b = right.evaluate(values);
            if (a == null || b == null) {
                return null;
            }
            return switch (operator) {
                case '+' -> a.add(b, PRECISION);
                case '-' -> a.subtract(b, PRECISION);
                case '*' -> a.multiply(b, PRECISION);
                case '/' -> b.signum() == 0 ? null : a.divide(b, PRECISION);
                default -> throw new IllegalStateException("Unexpected arithmetic operator");
            };
        }
    }

    private static class Parser {
        private final String value;
        private final Set<String> fields = new LinkedHashSet<>();
        private int position;

        Parser(String value) {
            this.value = value;
        }

        Expression sum() {
            Expression expression = product();
            while (true) {
                if (take('+')) {
                    expression = new Arithmetic(expression, '+', product());
                } else if (take('-')) {
                    expression = new Arithmetic(expression, '-', product());
                } else {
                    return expression;
                }
            }
        }

        Expression product() {
            Expression expression = atom();
            while (true) {
                if (take('*')) {
                    expression = new Arithmetic(expression, '*', atom());
                } else if (take('/')) {
                    expression = new Arithmetic(expression, '/', atom());
                } else {
                    return expression;
                }
            }
        }

        Expression atom() {
            if (take('(')) {
                Expression nested = sum();
                if (!take(')')) {
                    throw invalid();
                }
                return nested;
            }
            if (take('-')) {
                return new Arithmetic(ignored -> BigDecimal.ZERO, '-', atom());
            }
            var field = IDENTIFIER.matcher(value).region(position, value.length());
            if (field.lookingAt()) {
                String name = field.group();
                position = field.end();
                fields.add(name);
                return values -> values.get(name);
            }
            var number = NUMBER.matcher(value).region(position, value.length());
            if (number.lookingAt()) {
                BigDecimal literal = new BigDecimal(number.group(), PRECISION);
                position = number.end();
                return ignored -> literal;
            }
            throw invalid();
        }

        boolean take(char expected) {
            skipSpace();
            if (position < value.length() && value.charAt(position) == expected) {
                position++;
                return true;
            }
            return false;
        }

        void skipSpace() {
            while (position < value.length() && Character.isWhitespace(value.charAt(position))) {
                position++;
            }
        }
    }
}
