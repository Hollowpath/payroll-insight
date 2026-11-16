package com.portfolio.hrpayroll.payroll.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.hrpayroll.payroll.run.CanonicalJson.Amount;
import com.portfolio.hrpayroll.payroll.run.CanonicalJson.Exact;
import com.portfolio.hrpayroll.payroll.run.CanonicalJson.Ratio;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The canonical serialization (plan 2.1): its own rules, not Jackson defaults. Golden strings are typed literals. */
class CanonicalJsonTest {
    static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    @Test
    void goldenFileCoversEveryFieldClass() {
        Map<String, Object> doc = map(
                "z", 1,
                "a", map("b", List.of(1, 2L, BigInteger.TEN), "a", null, "t", true, "f", false),
                "money", new Amount(new BigDecimal("2600.00")),
                "exact", new Exact(new BigDecimal("1830.0077")),
                "ratio", new Ratio(BigInteger.valueOf(3_100_000L * 25), BigInteger.valueOf(30)),
                "whole", new Ratio(BigInteger.valueOf(60), BigInteger.valueOf(30)),
                "date", LocalDate.of(2026, 1, 31),
                "month", YearMonth.of(2026, 2),
                "at", Instant.parse("2026-01-31T10:15:30.123456Z"),
                "id", UUID.fromString("00000000-0000-0000-0000-000000000001"),
                "text", "café \"q\" \\ \n\t\u0001");
        assertThat(CanonicalJson.write(doc)).isEqualTo(
                "{\"a\":{\"a\":null,\"b\":[1,2,10],\"f\":false,\"t\":true},"
                        + "\"at\":\"2026-01-31T10:15:30.123456Z\",\"date\":\"2026-01-31\","
                        + "\"exact\":\"1830.0077\",\"id\":\"00000000-0000-0000-0000-000000000001\","
                        + "\"money\":\"2600.00\",\"month\":\"2026-02\",\"ratio\":\"7750000/3\",\"text\":\"café \\\"q\\\" \\\\ \\n\\t\\u0001\","
                        + "\"whole\":\"2\",\"z\":1}");
    }

    @Test
    void keyOrderAndInsertionOrderDoNotMatter() {
        Map<String, Object> a = map("x", 1, "y", 2, "m", map("q", 1, "p", 2));
        Map<String, Object> b = map("m", map("p", 2, "q", 1), "y", 2, "x", 1);
        assertThat(CanonicalJson.write(a)).isEqualTo(CanonicalJson.write(b)).isEqualTo("{\"m\":{\"p\":2,\"q\":1},\"x\":1,\"y\":2}");
        // Arrays keep their order.
        assertThat(CanonicalJson.write(List.of(3, 1, 2))).isEqualTo("[3,1,2]");
        assertThat(CanonicalJson.write(Map.of())).isEqualTo("{}");
        assertThat(CanonicalJson.write(List.of())).isEqualTo("[]");
    }

    @Test
    void amountsMustHaveExactlyTwoDecimals() {
        assertThat(CanonicalJson.write(new Amount(new BigDecimal("0.00")))).isEqualTo("\"0.00\"");
        assertThat(CanonicalJson.write(new Amount(new BigDecimal("-262.32")))).isEqualTo("\"-262.32\"");
        for (String bad : List.of("1", "1.5", "1.005", "1.0", "1E+2")) {
            assertThatThrownBy(() -> new Amount(new BigDecimal(bad))).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new Amount(null)).isInstanceOf(IllegalArgumentException.class);
        // A large amount keeps every digit and never uses an exponent.
        BigDecimal big = new BigDecimal(BigInteger.TEN.pow(40), 2);
        assertThat(CanonicalJson.write(new Amount(big))).isEqualTo("\"1" + "0".repeat(38) + ".00\"");
    }

    @Test
    void exactIntermediatesKeepEveryDigitWithoutExponentOrRounding() {
        assertThat(CanonicalJson.write(new Exact(new BigDecimal("1830.0077")))).isEqualTo("\"1830.0077\"");
        assertThat(CanonicalJson.write(new Exact(new BigDecimal("1E+3")))).isEqualTo("\"1000\"");
        assertThat(CanonicalJson.write(new Exact(new BigDecimal("0.0000000001")))).isEqualTo("\"0.0000000001\"");
        assertThat(CanonicalJson.write(new Exact(new BigDecimal("-58.3864")))).isEqualTo("\"-58.3864\"");
        assertThatThrownBy(() -> new Exact(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void ratiosAreReducedAndNeverRoundedAndWholeNumbersAreIntegers() {
        // 3100.00 x 27 / 28 in sen: 8,370,000 / 28 reduces to 2,092,500 / 7.
        assertThat(CanonicalJson.write(new Ratio(BigInteger.valueOf(8_370_000), BigInteger.valueOf(28)))).isEqualTo("\"2092500/7\"");
        assertThat(CanonicalJson.write(new Ratio(BigInteger.valueOf(-6), BigInteger.valueOf(4)))).isEqualTo("\"-3/2\"");
        assertThat(CanonicalJson.write(new Ratio(BigInteger.ZERO, BigInteger.valueOf(7)))).isEqualTo("\"0\"");
        assertThatThrownBy(() -> new Ratio(BigInteger.ONE, BigInteger.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Ratio(BigInteger.ONE, BigInteger.valueOf(-2))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Ratio(null, BigInteger.ONE)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void floatingPointAndBareDecimalsAreRefused() {
        assertThatThrownBy(() -> CanonicalJson.write(1.5d)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Double");
        assertThatThrownBy(() -> CanonicalJson.write(1.5f)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CanonicalJson.write(new BigDecimal("1.50"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CanonicalJson.write(map("nested", List.of(new BigDecimal("2"))))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CanonicalJson.write(new Object())).isInstanceOf(IllegalArgumentException.class);
        Map<Object, Object> badKey = new LinkedHashMap<>();
        badKey.put(1, "x");
        assertThatThrownBy(() -> CanonicalJson.write(badKey)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void instantsAreUtcWithFixedMicrosecondPrecision() {
        assertThat(CanonicalJson.write(Instant.parse("2026-01-31T00:00:00Z"))).isEqualTo("\"2026-01-31T00:00:00.000000Z\"");
        assertThat(CanonicalJson.write(Instant.parse("2026-01-31T10:15:30.5Z"))).isEqualTo("\"2026-01-31T10:15:30.500000Z\"");
    }

    @Test
    void parseRoundTripsCanonicalTextExactly() {
        Map<String, Object> doc = map(
                "list", List.of(map("k", "v"), "s", 3, true),
                "amount", new Amount(new BigDecimal("12.30")),
                "empty", Map.of(),
                "esc", "line\nbreak \"quoted\" back\\slash \u0007 café",
                "neg", -5,
                "nul", null);
        String text = CanonicalJson.write(doc);
        Object parsed = CanonicalJson.parse(text);
        assertThat(CanonicalJson.write(parsed)).isEqualTo(text);
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) parsed;
        assertThat(m.get("amount")).isEqualTo("12.30");
        assertThat(m.get("neg")).isEqualTo(BigInteger.valueOf(-5));
        assertThat(m.get("esc")).isEqualTo("line\nbreak \"quoted\" back\\slash \u0007 café");
        assertThat(m.get("nul")).isNull();
    }

    @Test
    void parseRefusesAnythingThatIsNotCanonical() {
        for (String bad : List.of("{\"b\":1,\"a\":2}", "{\"a\":1,\"a\":2}", "{\"a\":1.5}", "{\"a\":1e3}", "{\"a\":01}", "{\"a\":-}",
                "[1, 2]", "{\"a\":1} ", "{\"a\":1}x", "\"unterminated", "{\"a\":tru}", "", "[1,]")) {
            assertThatThrownBy(() -> CanonicalJson.parse(bad)).as(bad).isInstanceOf(RuntimeException.class);
        }
    }

    @Test
    void roundTripOfARandomishPayloadIsStable() {
        List<Object> items = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            items.add(map("id", i, "amt", new Amount(new BigDecimal(BigInteger.valueOf(i * 37L), 2)), "r", new Ratio(BigInteger.valueOf(i), BigInteger.valueOf(7))));
        }
        String text = CanonicalJson.write(map("items", items));
        assertThat(CanonicalJson.write(CanonicalJson.parse(text))).isEqualTo(text);
        assertThat(IdempotencyService.hash(text)).hasSize(64);
    }
}
