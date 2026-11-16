package com.portfolio.hrpayroll.payroll.run;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Canonical JSON for payroll payloads (plan section 2.1): UTF-8, object keys sorted by code point, no insignificant
 * whitespace, ISO-8601 dates, UTC instants with fixed microsecond precision, and numbers typed by the field's class,
 * never by a global rule:
 * <ul>
 *   <li>{@link Amount}: a payable amount, a string with exactly two decimals;</li>
 *   <li>{@link Exact}: an exact intermediate, the plain decimal string of an exact result (no exponent, no rounding);</li>
 *   <li>{@link Ratio}: an exact non-terminating or unreduced value as a reduced rational {@code "n/d"};</li>
 *   <li>integers ({@code int}, {@code long}, {@link BigInteger}): JSON integers.</li>
 * </ul>
 * A bare {@link BigDecimal}, {@code double} or {@code float} is refused, as is a decimal whose scale the type cannot
 * reproduce, so no precision can be dropped silently. {@link #parse} reads canonical text back into maps, lists,
 * strings, {@link BigInteger}, booleans and null, so {@code write(parse(text))} equals {@code text} for canonical text.
 */
public final class CanonicalJson {
    private CanonicalJson() {}

    private static final DateTimeFormatter INSTANT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'").withZone(ZoneOffset.UTC);

    /** A payable amount: exactly two decimals, else refused. */
    public record Amount(BigDecimal value) {
        public Amount {
            if (value == null) {
                throw new IllegalArgumentException("An amount must not be null (use null for an absent value)");
            }
            if (value.scale() != 2) {
                throw new IllegalArgumentException("A payable amount must have exactly two decimals: " + value.toPlainString());
            }
        }

        public static Amount of(BigDecimal v) {
            return new Amount(v);
        }
    }

    /** An exact decimal result written with {@link BigDecimal#toPlainString()}. */
    public record Exact(BigDecimal value) {
        public Exact {
            if (value == null) {
                throw new IllegalArgumentException("An exact value must not be null (use null for an absent value)");
            }
        }
    }

    /** An exact quotient kept as a reduced rational; a whole number is written as an integer string. */
    public record Ratio(BigInteger numerator, BigInteger denominator) {
        public Ratio {
            if (numerator == null || denominator == null || denominator.signum() <= 0) {
                throw new IllegalArgumentException("A ratio needs a numerator and a positive denominator");
            }
            BigInteger g = numerator.gcd(denominator);
            if (g.signum() != 0) {
                numerator = numerator.divide(g);
                denominator = denominator.divide(g);
            }
        }

        String text() {
            return denominator.equals(BigInteger.ONE) ? numerator.toString() : numerator + "/" + denominator;
        }
    }

    public static String write(Object value) {
        StringBuilder sb = new StringBuilder();
        append(sb, value);
        return sb.toString();
    }

    private static void append(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof Boolean b) {
            sb.append(b ? "true" : "false");
        } else if (v instanceof Integer || v instanceof Long || v instanceof Short || v instanceof Byte || v instanceof BigInteger) {
            sb.append(v);
        } else if (v instanceof Amount a) {
            string(sb, a.value().toPlainString());
        } else if (v instanceof Exact e) {
            string(sb, e.value().toPlainString());
        } else if (v instanceof Ratio r) {
            string(sb, r.text());
        } else if (v instanceof String s) {
            string(sb, s);
        } else if (v instanceof LocalDate d) {
            string(sb, d.toString());
        } else if (v instanceof java.time.YearMonth m) {
            string(sb, m.toString());
        } else if (v instanceof Instant i) {
            string(sb, INSTANT.format(i));
        } else if (v instanceof Enum<?> e) {
            string(sb, e.name());
        } else if (v instanceof java.util.UUID u) {
            string(sb, u.toString());
        } else if (v instanceof Map<?, ?> m) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!(e.getKey() instanceof String k)) {
                    throw new IllegalArgumentException("Object keys must be strings");
                }
                if (sorted.put(k, e.getValue()) != null) {
                    throw new IllegalArgumentException("Duplicate key " + k);
                }
            }
            sb.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> e : sorted.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                string(sb, e.getKey());
                sb.append(':');
                append(sb, e.getValue());
            }
            sb.append('}');
        } else if (v instanceof Collection<?> c) {
            sb.append('[');
            boolean first = true;
            for (Object o : c) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                append(sb, o);
            }
            sb.append(']');
        } else if (v instanceof BigDecimal || v instanceof Double || v instanceof Float) {
            throw new IllegalArgumentException("Wrap decimals in Amount, Exact or Ratio; " + v.getClass().getSimpleName() + " is refused");
        } else {
            throw new IllegalArgumentException("Unsupported value " + v.getClass().getName());
        }
    }

    private static void string(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    // ---- parsing (canonical text only: no whitespace, integers only)

    public static Object parse(String text) {
        Parser p = new Parser(text);
        Object v = p.value();
        if (p.i != text.length()) {
            throw new IllegalArgumentException("Trailing content at " + p.i);
        }
        return v;
    }

    private static final class Parser {
        final String s;
        int i;

        Parser(String s) {
            this.s = s;
        }

        Object value() {
            if (i >= s.length()) {
                throw new IllegalArgumentException("Unexpected end");
            }
            char c = s.charAt(i);
            switch (c) {
                case '{': {
                    i++;
                    Map<String, Object> m = new LinkedHashMap<>();
                    if (peek('}')) {
                        i++;
                        return m;
                    }
                    String previous = null;
                    while (true) {
                        String k = str();
                        if (previous != null && k.compareTo(previous) <= 0) {
                            throw new IllegalArgumentException("Keys are not strictly sorted at " + k);
                        }
                        previous = k;
                        expect(':');
                        m.put(k, value());
                        if (peek(',')) {
                            i++;
                        } else {
                            expect('}');
                            return m;
                        }
                    }
                }
                case '[': {
                    i++;
                    List<Object> l = new ArrayList<>();
                    if (peek(']')) {
                        i++;
                        return l;
                    }
                    while (true) {
                        l.add(value());
                        if (peek(',')) {
                            i++;
                        } else {
                            expect(']');
                            return l;
                        }
                    }
                }
                case '"':
                    return str();
                case 't':
                    return literal("true", Boolean.TRUE);
                case 'f':
                    return literal("false", Boolean.FALSE);
                case 'n':
                    return literal("null", null);
                default:
                    return number();
            }
        }

        Object literal(String word, Object v) {
            if (!s.startsWith(word, i)) {
                throw new IllegalArgumentException("Bad literal at " + i);
            }
            i += word.length();
            return v;
        }

        Object number() {
            int start = i;
            if (peek('-')) {
                i++;
            }
            while (i < s.length() && Character.isDigit(s.charAt(i))) {
                i++;
            }
            String t = s.substring(start, i);
            if (t.isEmpty() || t.equals("-") || (t.length() > 1 && t.startsWith("0")) || (i < s.length() && ".eE".indexOf(s.charAt(i)) >= 0)) {
                throw new IllegalArgumentException("Only canonical integers are allowed at " + start);
            }
            return new BigInteger(t);
        }

        String str() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (true) {
                if (i >= s.length()) {
                    throw new IllegalArgumentException("Unterminated string");
                }
                char c = s.charAt(i++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    char e = s.charAt(i++);
                    switch (e) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            i += 4;
                        }
                        default -> throw new IllegalArgumentException("Bad escape \\" + e);
                    }
                } else {
                    sb.append(c);
                }
            }
        }

        boolean peek(char c) {
            return i < s.length() && s.charAt(i) == c;
        }

        void expect(char c) {
            if (!peek(c)) {
                throw new IllegalArgumentException("Expected '" + c + "' at " + i);
            }
            i++;
        }
    }
}
