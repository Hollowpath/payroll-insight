package com.portfolio.hrpayroll.payroll.statutory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.hrpayroll.payroll.statutory.RuleVersion.Scheme;
import com.portfolio.hrpayroll.payroll.statutory.RuleVersion.TableFormat;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRules.RuleVersionNotFoundException;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRules.StatutoryResourceException;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryTables.Act4FirstPhaseBand;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryTables.Act4PreBand;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryTables.EisBand;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryTables.EpfBand;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * The versioned statutory resources: published rows as typed literals (read from the official PDFs' text layers on
 * 2026-11-16 and spot-checked), structural validation, checksums and period selection. Nothing here asks the production
 * parser what the published values are.
 */
class StatutoryResourceTest {
    static BigDecimal m(String s) {
        return new BigDecimal(s);
    }

    static YearMonth ym(int y, int m) {
        return YearMonth.of(y, m);
    }

    // ---- published rows

    @Test
    void epfPartAPublishedRows() {
        List<EpfBand> b = TestRules.rules().epf(ym(2026, 1)).bands();
        assertThat(b).hasSize(401);
        assertEpf(b.get(0), 1, "0.00", "10.00", "0.00", "0.00", "0.00"); // RM0.01 to RM10.00 is NIL
        assertEpf(b.get(1), 2, "10.00", "20.00", "3.00", "3.00", "6.00");
        assertEpf(b.get(2), 3, "20.00", "40.00", "6.00", "5.00", "11.00");
        assertEpf(b.get(6), 7, "100.00", "120.00", "16.00", "14.00", "30.00");
        assertEpf(b.get(50), 51, "980.00", "1000.00", "130.00", "110.00", "240.00");
        assertEpf(b.get(51), 52, "1000.00", "1020.00", "133.00", "113.00", "246.00");
        assertEpf(b.get(249), 250, "4960.00", "4980.00", "648.00", "548.00", "1196.00");
        assertEpf(b.get(250), 251, "4980.00", "5000.00", "650.00", "550.00", "1200.00"); // last 13% band
        assertEpf(b.get(251), 252, "5000.00", "5100.00", "612.00", "561.00", "1173.00"); // first 12% band, RM100 wide
        assertEpf(b.get(252), 253, "5100.00", "5200.00", "624.00", "572.00", "1196.00");
        assertEpf(b.get(399), 400, "19800.00", "19900.00", "2388.00", "2189.00", "4577.00");
        assertEpf(b.get(400), 401, "19900.00", "20000.00", "2400.00", "2200.00", "4600.00");
        // Fixture rows used by SC-01..SC-19 and WE-B01.
        assertEpf(find(b, "3240.00"), 0, "3220.00", "3240.00", "422.00", "357.00", "779.00");
        assertEpf(find(b, "3240.01"), 0, "3240.00", "3260.00", "424.00", "359.00", "783.00");
    }

    static EpfBand find(List<EpfBand> bands, String wage) {
        return StatutoryTables.find(bands, m(wage)).orElseThrow();
    }

    static void assertEpf(EpfBand b, int row, String over, String upto, String employer, String employee, String total) {
        if (row != 0) {
            assertThat(b.row()).isEqualTo(row);
        }
        assertThat(b.over()).isEqualTo(m(over));
        assertThat(b.upto()).isEqualTo(m(upto));
        assertThat(b.employer()).isEqualTo(m(employer));
        assertThat(b.employee()).isEqualTo(m(employee));
        assertThat(b.total()).isEqualTo(m(total));
    }

    @Test
    void act4PreSkbbkPublishedRows() {
        List<Act4PreBand> b = ((StatutoryRules.Act4Pre) TestRules.rules().act4(ym(2026, 5))).bands();
        assertThat(b).hasSize(65);
        pre(b.get(0), 1, "0.00", "30.00", "0.40", "0.10", "0.30");
        pre(b.get(8), 9, "400.00", "500.00", "7.85", "2.25", "5.60");
        pre(b.get(9), 10, "500.00", "600.00", "9.65", "2.75", "6.90");
        pre(b.get(18), 19, "1400.00", "1500.00", "25.35", "7.25", "18.10");
        pre(b.get(29), 30, "2500.00", "2600.00", "44.65", "12.75", "31.90");
        pre(b.get(32), 33, "2800.00", "2900.00", "49.85", "14.25", "35.60");
        pre(b.get(62), 63, "5800.00", "5900.00", "102.35", "29.25", "73.10");
        pre(b.get(63), 64, "5900.00", "6000.00", "104.15", "29.75", "74.40");
        pre(b.get(64), 65, "6000.00", null, "104.15", "29.75", "74.40");
    }

    static void pre(Act4PreBand b, int row, String over, String upto, String fe, String fee, String se) {
        assertThat(b.row()).isEqualTo(row);
        assertThat(b.over()).isEqualTo(m(over));
        assertThat(b.upto()).isEqualTo(upto == null ? null : m(upto));
        assertThat(b.firstEmployer()).isEqualTo(m(fe));
        assertThat(b.firstEmployee()).isEqualTo(m(fee));
        assertThat(b.secondEmployer()).isEqualTo(m(se));
    }

    @Test
    void a1788FirstPhasePublishedRows() {
        List<Act4FirstPhaseBand> b = ((StatutoryRules.Act4FirstPhase) TestRules.rules().act4(ym(2026, 6))).bands();
        assertThat(b).hasSize(65);
        // Part I / Part IV columns as published: employer A, employer B, employee A, employee SKBBK, total | employer EI, employee SKBBK, total.
        a1788(b.get(0), 1, "0.00", "30.00", "0.10", "0.30", "0.10", "0.20", "0.70", "0.30", "0.20", "0.50");
        a1788(b.get(8), 9, "400.00", "500.00", "2.25", "5.60", "2.25", "3.35", "13.45", "5.60", "3.35", "8.95");
        a1788(b.get(9), 10, "500.00", "600.00", "2.75", "6.90", "2.75", "4.15", "16.55", "6.90", "4.15", "11.05");
        a1788(b.get(15), 16, "1100.00", "1200.00", "5.75", "14.40", "5.75", "8.65", "34.55", "14.40", "8.65", "23.05");
        a1788(b.get(29), 30, "2500.00", "2600.00", "12.75", "31.90", "12.75", "19.15", "76.55", "31.90", "19.15", "51.05");
        a1788(b.get(32), 33, "2800.00", "2900.00", "14.25", "35.60", "14.25", "21.35", "85.45", "35.60", "21.35", "56.95");
        a1788(b.get(63), 64, "5900.00", "6000.00", "29.75", "74.40", "29.75", "44.65", "178.55", "74.40", "44.65", "119.05");
        a1788(b.get(64), 65, "6000.00", null, "29.75", "74.40", "29.75", "44.65", "178.55", "74.40", "44.65", "119.05");
    }

    static void a1788(Act4FirstPhaseBand b, int row, String over, String upto, String... v) {
        assertThat(b.row()).isEqualTo(row);
        assertThat(b.over()).isEqualTo(m(over));
        assertThat(b.upto()).isEqualTo(upto == null ? null : m(upto));
        assertThat(List.of(b.p1EmployerInvalidity(), b.p1EmployerEmploymentInjury(), b.p1EmployeeInvalidity(),
                b.p1EmployeeNonEmploymentInjury(), b.p1Total(), b.p4EmployerEmploymentInjury(),
                b.p4EmployeeNonEmploymentInjury(), b.p4Total()))
                .containsExactlyElementsOf(java.util.Arrays.stream(v).map(BigDecimal::new).toList());
    }

    @Test
    void eisPublishedRowsIncludingRow37() {
        List<EisBand> b = TestRules.rules().eis(ym(2026, 1)).bands();
        assertThat(b).hasSize(65);
        eis(b.get(0), 1, "0.00", "30.00", "0.05", "0.10");
        eis(b.get(8), 9, "400.00", "500.00", "0.90", "1.80");
        eis(b.get(9), 10, "500.00", "600.00", "1.10", "2.20");
        eis(b.get(36), 37, "3200.00", "3300.00", "6.50", "13.00");
        eis(b.get(63), 64, "5900.00", "6000.00", "11.90", "23.80");
        eis(b.get(64), 65, "6000.00", null, "11.90", "23.80");
    }

    static void eis(EisBand b, int row, String over, String upto, String each, String total) {
        assertThat(b.row()).isEqualTo(row);
        assertThat(b.over()).isEqualTo(m(over));
        assertThat(b.upto()).isEqualTo(upto == null ? null : m(upto));
        assertThat(b.eachSide()).isEqualTo(m(each));
        assertThat(b.total()).isEqualTo(m(total));
    }

    @Test
    void bandsAreContiguousOrderedAndExactSen() {
        StatutoryRules rules = TestRules.rules();
        check(rules.epf(ym(2026, 1)).bands());
        check(((StatutoryRules.Act4Pre) rules.act4(ym(2026, 5))).bands());
        check(((StatutoryRules.Act4FirstPhase) rules.act4(ym(2026, 6))).bands());
        check(rules.eis(ym(2026, 1)).bands());
    }

    static void check(List<? extends StatutoryTables.Band> bands) {
        BigDecimal prev = m("0.00");
        for (int i = 0; i < bands.size(); i++) {
            StatutoryTables.Band b = bands.get(i);
            assertThat(b.row()).isEqualTo(i + 1);
            assertThat(b.over()).as("row " + b.row()).isEqualTo(prev);
            assertThat(b.over().scale()).isEqualTo(2);
            if (b.upto() != null) {
                assertThat(b.upto()).isGreaterThan(b.over());
                assertThat(b.upto().scale()).isEqualTo(2);
                prev = b.upto();
            } else {
                assertThat(i).isEqualTo(bands.size() - 1);
            }
        }
    }

    @Test
    void bandLookupIsExactAtEveryOneSenEdge() {
        List<EpfBand> epf = TestRules.rules().epf(ym(2026, 1)).bands();
        for (EpfBand b : epf) {
            assertThat(StatutoryTables.find(epf, b.upto()).orElseThrow().row()).as("upper edge").isEqualTo(b.row());
            assertThat(StatutoryTables.find(epf, b.upto().add(m("0.01"))).map(EpfBand::row).orElse(402)).as("one sen over")
                    .isEqualTo(b.row() + 1);
        }
        assertThat(StatutoryTables.find(epf, m("0.00"))).isEmpty();
        assertThat(StatutoryTables.find(epf, m("20000.01"))).isEmpty();
        List<EisBand> eis = TestRules.rules().eis(ym(2026, 1)).bands();
        for (EisBand b : eis) {
            if (b.upto() != null) {
                assertThat(StatutoryTables.find(eis, b.upto()).orElseThrow().row()).isEqualTo(b.row());
                assertThat(StatutoryTables.find(eis, b.upto().add(m("0.01"))).orElseThrow().row()).isEqualTo(b.row() + 1);
            }
        }
        assertThat(StatutoryTables.find(eis, m("1000000.00")).orElseThrow().row()).isEqualTo(65);
    }

    // ---- V10 literals

    @Test
    void v10MigrationCarriesTheChecksumsIdentifiersAndPeriodsOfTheResources() throws Exception {
        String sql;
        try (var in = getClass().getClassLoader().getResourceAsStream("db/migration/V10__statutory_rule_versions.sql")) {
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        for (RuleVersion v : TestRules.versions()) {
            assertThat(sql).contains("'" + v.ruleId() + "'")
                    .contains("'" + v.resourcePath() + "'")
                    .contains("'" + v.resourceSha256() + "'")
                    .contains("DATE '" + v.effectiveFrom() + "'");
            if (v.effectiveTo() != null) {
                assertThat(sql).contains("DATE '" + v.effectiveTo() + "'");
            }
        }
    }

    // ---- checksums and malformed resources

    static StatutoryRules loadEdited(String path, RuleVersion template, UnaryOperator<String> edit) {
        String edited = edit.apply(TestRules.text(path));
        RuleVersion v = TestRules.version(template.ruleId(), template.scheme(), template.format(), path,
                StatutoryRuleLoader.sha256(edited), template.effectiveFrom(), template.effectiveTo());
        return StatutoryRuleLoader.load(List.of(v), p -> edited.getBytes(StandardCharsets.UTF_8));
    }

    static void assertRejected(String path, RuleVersion template, UnaryOperator<String> edit, String message) {
        assertThatThrownBy(() -> loadEdited(path, template, edit)).isInstanceOf(StatutoryResourceException.class)
                .hasMessageContaining(message);
    }

    @Test
    void checksumMismatchIsRejected() {
        RuleVersion good = TestRules.epf();
        RuleVersion wrong = TestRules.version(good.ruleId(), good.scheme(), good.format(), good.resourcePath(),
                "0".repeat(64), good.effectiveFrom(), good.effectiveTo());
        assertThatThrownBy(() -> StatutoryRuleLoader.load(List.of(wrong), StatutoryRuleLoader.classpathReader(getClass().getClassLoader())))
                .isInstanceOf(StatutoryResourceException.class).hasMessageContaining("checksum mismatch");
        // One changed sen under an unchanged checksum is caught too.
        String tampered = TestRules.text(TestRules.EPF).replace("\n2,10.00,20.00,3.00,3.00,6.00", "\n2,10.00,20.00,3.00,3.00,7.00");
        assertThatThrownBy(() -> StatutoryRuleLoader.load(List.of(good), p -> tampered.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(StatutoryResourceException.class).hasMessageContaining("checksum mismatch");
    }

    @Test
    void checksumIsIndependentOfLineEndings() {
        String crlf = TestRules.text(TestRules.EIS).replace("\n", "\r\n");
        StatutoryRules rules = StatutoryRuleLoader.load(List.of(TestRules.eis()), p -> crlf.getBytes(StandardCharsets.UTF_8));
        assertThat(rules.eis(ym(2026, 1)).bands()).hasSize(65);
    }

    @Test
    void missingResourceIsRejected() {
        assertThatThrownBy(() -> StatutoryRuleLoader.load(List.of(TestRules.eis()), p -> null))
                .isInstanceOf(StatutoryResourceException.class).hasMessageContaining("is missing");
        RuleVersion ghost = TestRules.version("EIS_GHOST", Scheme.EIS, TableFormat.EIS_ACT800, "statutory/does-not-exist.csv",
                "a".repeat(64), LocalDate.of(2030, 1, 1), null);
        assertThatThrownBy(() -> StatutoryRuleLoader.load(List.of(ghost), StatutoryRuleLoader.classpathReader(getClass().getClassLoader())))
                .isInstanceOf(StatutoryResourceException.class).hasMessageContaining("is missing");
    }

    @Test
    void malformedEpfTablesAreRejected() {
        RuleVersion t = TestRules.epf();
        String p = TestRules.EPF;
        assertRejected(p, t, s -> removeLine(s, "\n100,"), "row number");
        assertRejected(p, t, s -> s.replace("\n100,1960.00,1980.00", "\n100,1961.00,1980.00"), "gap or overlap");
        assertRejected(p, t, s -> s.replace("\n3,20.00,40.00,6.00,5.00,11.00", "\n3,20.00,40.00,6.00,5.00,12.00"), "total");
        assertRejected(p, t, s -> s.replace("\n3,20.00,40.00,6.00,5.00,11.00", "\n3,20.00,40.0,6.00,5.00,11.00"), "exact-sen");
        assertRejected(p, t, s -> s.replace("\n3,20.00,40.00,6.00,5.00,11.00", "\n3,20.00,40.00,6.50,5.00,11.50"), "whole ringgit");
        assertRejected(p, t, s -> s.replace("\n1,0.00,10.00,0.00,0.00,0.00", "\n1,0.00,10.00,1.00,0.00,1.00"), "NIL");
        assertRejected(p, t, s -> s.replace("\n251,4980.00,5000.00", "\n251,4980.00,5001.00"), "upper limit");
        assertRejected(p, t, s -> s.replace("row,over,upto,employer,employee,total", "row,over,upto,employee,employer,total"), "column header");
        assertRejected(p, t, s -> s.replace("#rule_id=EPF_THIRD_SCHEDULE_PART_A_2025_10", "#rule_id=OTHER"), "declares rule_id");
        assertRejected(p, t, s -> s.replace("#scheme=EPF", "#scheme=EIS"), "declares scheme");
        assertRejected(p, t, s -> s.replace("#format=EPF_PART_A", "#format=EIS_ACT800"), "declares format");
        assertRejected(p, t, s -> s.replace("\n3,20.00,40.00,6.00,5.00,11.00", "\n3,20.00,40.00,6.00,5.00,11.00,9"), "columns");
        assertRejected(p, t, s -> s.replace("\n3,20.00,40.00,6.00,5.00,11.00", "\n\n3,20.00,40.00,6.00,5.00,11.00"), "blank line");
        assertRejected(p, t, s -> s.substring(0, s.lastIndexOf("\n401,")) + "\n", "expected 401 rows");
        assertRejected(p, t, s -> s + "402,20000.00,20100.00,2412.00,2211.00,4623.00\n", "expected 401 rows");
        // A page number joined to an amount is a parse error, never a value.
        assertRejected(p, t, s -> s.replace("\n3,20.00,40.00,6.00,5.00,11.00", "\n3,20.00,40.00,6.00,5.00,11.0013"), "exact-sen");
        assertRejected(p, t, s -> s.replace("\n3,20.00,40.00,6.00,5.00,11.00", "\n3,20.00,40.00,6.00,5.00,1,100.00"), "columns");
        assertRejected(p, t, s -> s.replace("\n3,20.00,40.00,6.00,5.00,11.00", "\n3,20.00,40.00,NIL,5.00,11.00"), "exact-sen");
    }

    static String removeLine(String s, String marker) {
        int i = s.indexOf(marker);
        int j = s.indexOf('\n', i + 1);
        return s.substring(0, i) + s.substring(j);
    }

    @Test
    void malformedSocialSecurityTablesAreRejected() {
        RuleVersion pre = TestRules.pre();
        assertRejected(TestRules.PRE, pre, s -> removeLine(s, "\n30,"), "row number");
        assertRejected(TestRules.PRE, pre, s -> s.replace("\n65,6000.00,,104.15,29.75,74.40", "\n65,6000.00,6100.00,104.15,29.75,74.40"), "no upper limit");
        assertRejected(TestRules.PRE, pre, s -> s.replace("\n65,6000.00,,104.15,29.75,74.40", "\n65,6000.00,,104.20,29.75,74.40"), "ceiling");
        assertRejected(TestRules.PRE, pre, s -> s.replace("\n10,500.00,600.00", "\n10,500.00,650.00"), "expected 600.00");
        assertRejected(TestRules.PRE, pre, s -> s.replace("\n10,500.00,600.00", "\n10,501.00,600.00"), "gap or overlap");
        assertRejected(TestRules.PRE, pre, s -> s.substring(0, s.lastIndexOf("\n65,")) + "\n", "expected 65 rows");

        RuleVersion fp = TestRules.first();
        assertRejected(TestRules.FIRST, fp, s -> s.replace("\n30,2500.00,2600.00,12.75,31.90,12.75,19.15,76.55,", "\n30,2500.00,2600.00,12.75,31.90,12.75,19.15,76.50,"), "Part I total");
        assertRejected(TestRules.FIRST, fp, s -> s.replace(",31.90,19.15,51.05", ",31.90,19.15,51.00"), "Part IV total");
        assertRejected(TestRules.FIRST, fp, s -> s.replace("\n64,5900.00,6000.00", "\n64,5900.00,6001.00"), "expected 6000.00");

        RuleVersion eis = TestRules.eis();
        assertRejected(TestRules.EIS, eis, s -> s.replace("\n37,3200.00,3300.00,6.50,13.00", "\n37,3200.00,3300.00,6.50,12.00"), "twice the share");
        assertRejected(TestRules.EIS, eis, s -> s.replace("\n65,6000.00,,11.90,23.80", "\n65,6000.00,,11.80,23.60"), "ceiling");
        assertRejected(TestRules.EIS, eis, s -> s.replace("\n2,30.00,50.00", "\n2,31.00,50.00"), "gap or overlap");
    }

    // ---- period selection, versions and the absence of fallback

    @Test
    void periodSelectionIsExactAtMonthBoundaries() {
        StatutoryRules r = TestRules.rules();
        assertThat(r.act4(ym(2024, 10)).version().ruleId()).isEqualTo("ACT4_PRE_SKBBK_2024_10");
        assertThat(r.act4(ym(2026, 1)).version().ruleId()).isEqualTo("ACT4_PRE_SKBBK_2024_10");
        assertThat(r.act4(ym(2026, 5)).version().ruleId()).isEqualTo("ACT4_PRE_SKBBK_2024_10");
        assertThat(r.act4(ym(2026, 6)).version().ruleId()).isEqualTo("ACT4_A1788_FIRST_PHASE_2026_06");
        assertThat(r.act4(ym(2026, 12)).version().ruleId()).isEqualTo("ACT4_A1788_FIRST_PHASE_2026_06");
        assertThat(r.act4(ym(2028, 5)).version().ruleId()).isEqualTo("ACT4_A1788_FIRST_PHASE_2026_06");
        assertThat(r.epf(ym(2025, 10)).version().ruleId()).isEqualTo("EPF_THIRD_SCHEDULE_PART_A_2025_10");
        assertThat(r.eis(ym(2024, 10)).version().ruleId()).isEqualTo("EIS_ACT800_SECOND_SCHEDULE_2024_10");
    }

    @Test
    void missingVersionsAreNeverFilledByAFallback() {
        StatutoryRules r = TestRules.rules();
        assertThatThrownBy(() -> r.epf(ym(2025, 9))).isInstanceOf(RuleVersionNotFoundException.class);
        assertThatThrownBy(() -> r.act4(ym(2024, 9))).isInstanceOf(RuleVersionNotFoundException.class);
        assertThatThrownBy(() -> r.act4(ym(2028, 6))).isInstanceOf(RuleVersionNotFoundException.class)
                .hasMessageContaining("SOCSO");
        assertThatThrownBy(() -> r.eis(ym(2024, 9))).isInstanceOf(RuleVersionNotFoundException.class);
    }

    static StatutoryRules.Loaded eisVersion(String id, LocalDate from, LocalDate to) {
        RuleVersion v = TestRules.version(id, Scheme.EIS, TableFormat.EIS_ACT800, TestRules.EIS, TestRules.sha(TestRules.EIS), from, to);
        return new StatutoryRules.Eis(v, TestRules.rules().eis(ym(2026, 1)).bands());
    }

    @Test
    void duplicateIdsAndOverlappingPeriodsAreRejected() {
        StatutoryRules.Loaded a = eisVersion("EIS_A", LocalDate.of(2024, 10, 1), LocalDate.of(2026, 5, 31));
        assertThatThrownBy(() -> StatutoryRules.of(List.of(a, eisVersion("EIS_A", LocalDate.of(2026, 6, 1), null))))
                .isInstanceOf(StatutoryResourceException.class).hasMessageContaining("duplicate");
        // Overlapping by one month, and an open-ended earlier version overlapping any later one.
        assertThatThrownBy(() -> StatutoryRules.of(List.of(a, eisVersion("EIS_B", LocalDate.of(2026, 5, 1), null))))
                .isInstanceOf(StatutoryResourceException.class).hasMessageContaining("overlaps");
        // An explicit end reaching the next version's first month is an overlap; two versions starting in one month are refused.
        assertThatThrownBy(() -> StatutoryRules.of(List.of(eisVersion("EIS_E", LocalDate.of(2024, 10, 1), LocalDate.of(2026, 6, 30)),
                eisVersion("EIS_F", LocalDate.of(2026, 6, 1), null)))).isInstanceOf(StatutoryResourceException.class)
                .hasMessageContaining("overlaps");
        assertThatThrownBy(() -> StatutoryRules.of(List.of(eisVersion("EIS_G", LocalDate.of(2026, 6, 1), null),
                eisVersion("EIS_H", LocalDate.of(2026, 6, 1), null)))).isInstanceOf(StatutoryResourceException.class)
                .hasMessageContaining("same month");
        // Order of listing is irrelevant to the check.
        assertThatThrownBy(() -> StatutoryRules.of(List.of(eisVersion("EIS_B", LocalDate.of(2026, 5, 1), null), a)))
                .isInstanceOf(StatutoryResourceException.class);
        // Adjacent periods are legal; a gap between periods is legal and simply has no version (no fallback).
        StatutoryRules adjacent = StatutoryRules.of(List.of(a, eisVersion("EIS_C", LocalDate.of(2026, 6, 1), null)));
        assertThat(adjacent.eis(ym(2026, 5)).version().ruleId()).isEqualTo("EIS_A");
        assertThat(adjacent.eis(ym(2026, 6)).version().ruleId()).isEqualTo("EIS_C");
        StatutoryRules gapped = StatutoryRules.of(List.of(a, eisVersion("EIS_D", LocalDate.of(2026, 8, 1), null)));
        assertThatThrownBy(() -> gapped.eis(ym(2026, 6))).isInstanceOf(RuleVersionNotFoundException.class);
        assertThatThrownBy(() -> gapped.eis(ym(2026, 7))).isInstanceOf(RuleVersionNotFoundException.class);
        assertThat(gapped.eis(ym(2026, 8)).version().ruleId()).isEqualTo("EIS_D");
    }

    /** A version whose table has one distinguishable EIS row amount is unnecessary: identity is enough to prove selection. */
    @Test
    void anOpenEndedVersionIsActiveUntilASuccessorIsAppendedWithoutChangingTheHistoricalRow() {
        StatutoryRules.Loaded historical = eisVersion("EIS_HIST", LocalDate.of(2024, 10, 1), null);
        StatutoryRules alone = StatutoryRules.of(List.of(historical));
        assertThat(alone.eis(ym(2024, 10)).version().ruleId()).isEqualTo("EIS_HIST");
        assertThat(alone.eis(ym(2040, 1)).version().ruleId()).isEqualTo("EIS_HIST"); // active until superseded
        // Appending a successor changes nothing about the historical row (same object, still open-ended).
        StatutoryRules.Loaded successor = eisVersion("EIS_NEW", LocalDate.of(2027, 1, 1), null);
        StatutoryRules both = StatutoryRules.of(List.of(historical, successor));
        assertThat(both.versions()).contains(historical.version(), successor.version());
        assertThat(historical.version().effectiveTo()).isNull();
        // Historical selection: every month before the successor starts uses the historical version.
        assertThat(both.eis(ym(2024, 10)).version().ruleId()).isEqualTo("EIS_HIST");
        assertThat(both.eis(ym(2026, 12)).version().ruleId()).isEqualTo("EIS_HIST");
        // Successor selection: the successor's first month and every later month use it.
        assertThat(both.eis(ym(2027, 1)).version().ruleId()).isEqualTo("EIS_NEW");
        assertThat(both.eis(ym(2035, 6)).version().ruleId()).isEqualTo("EIS_NEW");
        // Listing order does not matter.
        assertThat(StatutoryRules.of(List.of(successor, historical)).eis(ym(2026, 12)).version().ruleId()).isEqualTo("EIS_HIST");
        // Before the first version starts there is nothing (no fallback to a later one either).
        assertThatThrownBy(() -> both.eis(ym(2024, 9))).isInstanceOf(RuleVersionNotFoundException.class);
    }

    @Test
    void anExplicitEndThatIsNotSupersededIsAGapAndNeverFallsBackToAnOlderVersion() {
        StatutoryRules.Loaded first = eisVersion("EIS_ONE", LocalDate.of(2024, 10, 1), null);
        StatutoryRules.Loaded second = eisVersion("EIS_TWO", LocalDate.of(2026, 1, 1), LocalDate.of(2026, 6, 30));
        StatutoryRules rules = StatutoryRules.of(List.of(first, second));
        assertThat(rules.eis(ym(2025, 12)).version().ruleId()).isEqualTo("EIS_ONE");
        assertThat(rules.eis(ym(2026, 1)).version().ruleId()).isEqualTo("EIS_TWO");
        assertThat(rules.eis(ym(2026, 6)).version().ruleId()).isEqualTo("EIS_TWO");
        // After TWO ends the open-ended ONE is older and must NOT be used: the month is unsupported.
        assertThatThrownBy(() -> rules.eis(ym(2026, 7))).isInstanceOf(RuleVersionNotFoundException.class);
        assertThatThrownBy(() -> rules.eis(ym(2030, 1))).isInstanceOf(RuleVersionNotFoundException.class);
        // A later successor closes the gap only from its own start month.
        StatutoryRules.Loaded third = eisVersion("EIS_THREE", LocalDate.of(2026, 9, 1), null);
        StatutoryRules healed = StatutoryRules.of(List.of(first, second, third));
        assertThatThrownBy(() -> healed.eis(ym(2026, 7))).isInstanceOf(RuleVersionNotFoundException.class);
        assertThatThrownBy(() -> healed.eis(ym(2026, 8))).isInstanceOf(RuleVersionNotFoundException.class);
        assertThat(healed.eis(ym(2026, 9)).version().ruleId()).isEqualTo("EIS_THREE");
        // The seeded set keeps its finite SKBBK First Phase gap after May 2028 (existing explicit end, no successor).
        assertThatThrownBy(() -> TestRules.rules().act4(ym(2028, 6))).isInstanceOf(RuleVersionNotFoundException.class);
    }

    @Test
    void malformedPcbTablesAndParametersAreRejected() {
        RuleVersion t = TestRules.pcb();
        String p = TestRules.PCB;
        assertRejected(p, t, s -> s.replace("#param.individual_deduction=9000.00\n", ""), "parameters must be exactly");
        assertRejected(p, t, s -> s.replace("#param.category=1", "#param.category=2"), "only Category 1");
        assertRejected(p, t, s -> s.replace("#param.threshold=10.00", "#param.threshold=10"), "exact-sen");
        assertRejected(p, t, s -> s.replace("#param.threshold=10.00", "#param.threshold=0.00"), "positive");
        assertRejected(p, t, s -> s.replace("#param.category=1", "#param.category=1\n#param.category=1"), "duplicate parameter");
        assertRejected(p, t, s -> s.replace("\n4,50000.00,70000.00,50000.00,0.11,1500.00,1500.00", "\n4,50000.00,70000.00,50000.00,0.11,1500.0,1500.00"), "B value");
        assertRejected(p, t, s -> s.replace("\n4,50000.00,70000.00,50000.00,0.11", "\n4,50000.00,70000.00,50000.00,0.1"), "two-decimal");
        assertRejected(p, t, s -> s.replace("\n4,50000.00,70000.00,50000.00,0.11", "\n4,50000.00,70000.00,50000.00,0.03"), "rate does not increase");
        assertRejected(p, t, s -> s.replace("\n4,50000.00,70000.00,50000.00", "\n4,50001.00,70000.00,50000.00"), "gap or overlap");
        assertRejected(p, t, s -> s.replace("\n4,50000.00,70000.00,50000.00", "\n4,50000.00,70000.00,49000.00"), "M must equal");
        assertRejected(p, t, s -> s.replace("\n4,50000.00,70000.00,", "\n4,50000.00,71000.00,"), "expected 70000.00");
        assertRejected(p, t, s -> s.replace("\n9,2000000.00,,", "\n9,2000000.00,3000000.00,"), "open top row");
        assertRejected(p, t, s -> removeLine(s, "\n5,"), "row number");
        assertRejected(p, t, s -> s.replace("#format=PCB_MTD_TABLE_1", "#format=EIS_ACT800"), "declares format");
        assertRejected(p, t, s -> s.replace("row,over,upto,m,rate,b_category_1_and_3,b_category_2", "row,over,upto,m,rate,b_category_1_and_3"), "column header");
        StatutoryRules rules = TestRules.rules();
        assertThat(rules.pcb(ym(2026, 1)).version().ruleId()).isEqualTo("PCB_MTD_2026_TABLE_1");
        assertThatThrownBy(() -> rules.pcb(ym(2027, 1))).isInstanceOf(RuleVersionNotFoundException.class);
        assertThatThrownBy(() -> rules.pcb(ym(2025, 12))).isInstanceOf(RuleVersionNotFoundException.class);
    }

    @Test
    void ruleVersionRejectsInvalidMetadata() {
        assertThatThrownBy(() -> TestRules.version("X", Scheme.EIS, TableFormat.EIS_ACT800, "p", "a".repeat(64), LocalDate.of(2026, 1, 2), null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("first day");
        assertThatThrownBy(() -> TestRules.version("X", Scheme.EIS, TableFormat.EIS_ACT800, "p", "a".repeat(64), LocalDate.of(2026, 1, 1), LocalDate.of(2026, 3, 30)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("last day");
        assertThatThrownBy(() -> TestRules.version("X", Scheme.EIS, TableFormat.EIS_ACT800, "p", "A".repeat(64), LocalDate.of(2026, 1, 1), null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("checksum");
        assertThatThrownBy(() -> TestRules.version("X", Scheme.EPF, TableFormat.EIS_ACT800, "p", "a".repeat(64), LocalDate.of(2026, 1, 1), null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("does not belong");
    }
}
