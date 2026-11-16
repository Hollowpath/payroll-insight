package com.portfolio.hrpayroll.payroll.statutory;

import com.portfolio.hrpayroll.payroll.statutory.RuleVersion.Scheme;
import com.portfolio.hrpayroll.payroll.statutory.RuleVersion.TableFormat;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

/**
 * The four reviewed rule versions, mirroring V10's identifiers and periods, with checksums computed from the classpath
 * resources (so table-focused tests exercise structure; the V10 literals are verified separately against the same files).
 */
public final class TestRules {
    private TestRules() {}

    public static final String EPF = "statutory/epf-part-a-2025-10.csv";
    public static final String PRE = "statutory/act4-pre-skbbk-2024-10.csv";
    public static final String FIRST = "statutory/act4-a1788-first-phase-2026-06.csv";
    public static final String EIS = "statutory/eis-act800-2024-10.csv";
    public static final String PCB = "statutory/pcb-mtd-2026-table-1.csv";

    public static String text(String path) {
        try (InputStream in = TestRules.class.getClassLoader().getResourceAsStream(path)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException | NullPointerException e) {
            throw new IllegalStateException("missing test resource " + path, e);
        }
    }

    public static String sha(String path) {
        return StatutoryRuleLoader.sha256(text(path));
    }

    public static RuleVersion version(String id, Scheme scheme, TableFormat format, String path, String sha,
                                      LocalDate from, LocalDate to) {
        return new RuleVersion(id, scheme, format, "TEST", from, to, "title", "https://example.invalid", null, path, sha, "note");
    }

    public static RuleVersion epf() {
        return version("EPF_THIRD_SCHEDULE_PART_A_2025_10", Scheme.EPF, TableFormat.EPF_PART_A, EPF, sha(EPF),
                LocalDate.of(2025, 10, 1), null);
    }

    public static RuleVersion pre() {
        return version("ACT4_PRE_SKBBK_2024_10", Scheme.SOCSO, TableFormat.ACT4_PRE_SKBBK, PRE, sha(PRE),
                LocalDate.of(2024, 10, 1), LocalDate.of(2026, 5, 31));
    }

    public static RuleVersion first() {
        return version("ACT4_A1788_FIRST_PHASE_2026_06", Scheme.SOCSO, TableFormat.ACT4_A1788_FIRST_PHASE, FIRST, sha(FIRST),
                LocalDate.of(2026, 6, 1), LocalDate.of(2028, 5, 31));
    }

    public static RuleVersion eis() {
        return version("EIS_ACT800_SECOND_SCHEDULE_2024_10", Scheme.EIS, TableFormat.EIS_ACT800, EIS, sha(EIS),
                LocalDate.of(2024, 10, 1), null);
    }

    public static RuleVersion pcb() {
        return version("PCB_MTD_2026_TABLE_1", Scheme.PCB, TableFormat.PCB_MTD_TABLE_1, PCB, sha(PCB),
                LocalDate.of(2026, 1, 1), LocalDate.of(2026, 12, 31));
    }

    public static List<RuleVersion> versions() {
        return List.of(epf(), pre(), first(), eis(), pcb());
    }

    public static StatutoryRules rules() {
        return StatutoryRuleLoader.load(versions(), StatutoryRuleLoader.classpathReader(TestRules.class.getClassLoader()));
    }
}
