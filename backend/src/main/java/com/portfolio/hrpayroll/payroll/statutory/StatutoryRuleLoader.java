package com.portfolio.hrpayroll.payroll.statutory;

import com.portfolio.hrpayroll.payroll.statutory.StatutoryRules.Loaded;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRules.StatutoryResourceException;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryTables.Act4FirstPhaseBand;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryTables.Act4PreBand;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryTables.EisBand;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryTables.EpfBand;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryTables.PcbBand;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Loads versioned statutory tables from resources, verifying each against its rule-version metadata: the SHA-256 of the
 * content (line endings normalized to LF so a checkout cannot change it), the declared identifier, scheme and format, and
 * the structure of the table (exact-sen amounts, ordered contiguous bands, expected row counts and boundaries, published
 * totals). Any failure throws {@link StatutoryResourceException}; nothing is skipped, defaulted or repaired.
 */
public final class StatutoryRuleLoader {
    private StatutoryRuleLoader() {}

    static final BigDecimal ZERO = new BigDecimal("0.00");
    static final BigDecimal EPF_CEILING = new BigDecimal("20000.00");
    static final BigDecimal SOCIAL_SECURITY_CEILING = new BigDecimal("6000.00");
    private static final Pattern MONEY = Pattern.compile("\\d{1,7}\\.\\d\\d");
    private static final Pattern ROW = Pattern.compile("[1-9]\\d{0,3}");

    public static StatutoryRules load(List<RuleVersion> versions, Function<String, byte[]> reader) {
        List<Loaded> loaded = new ArrayList<>();
        for (RuleVersion v : versions) {
            byte[] bytes = reader.apply(v.resourcePath());
            if (bytes == null) {
                throw new StatutoryResourceException(v.ruleId(), "resource " + v.resourcePath() + " is missing");
            }
            String text = new String(bytes, StandardCharsets.UTF_8).replace("\r\n", "\n");
            String actual = sha256(text);
            if (!actual.equals(v.resourceSha256())) {
                throw new StatutoryResourceException(v.ruleId(), "checksum mismatch for " + v.resourcePath()
                        + " (expected " + v.resourceSha256() + ", found " + actual + ")");
            }
            loaded.add(parse(v, text));
        }
        return StatutoryRules.of(loaded);
    }

    public static Function<String, byte[]> classpathReader(ClassLoader loader) {
        return path -> {
            try (InputStream in = loader.getResourceAsStream(path)) {
                return in == null ? null : in.readAllBytes();
            } catch (IOException e) {
                throw new StatutoryResourceException(path, "cannot be read: " + e.getMessage());
            }
        };
    }

    public static String sha256(String normalizedText) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(normalizedText.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- parsing

    static Loaded parse(RuleVersion v, String text) {
        List<String[]> rows = new ArrayList<>();
        java.util.Map<String, String> params = new java.util.LinkedHashMap<>();
        String declaredId = null, declaredScheme = null, declaredFormat = null, header = null;
        int lineNo = 0;
        for (String line : text.split("\n", -1)) {
            lineNo++;
            if (line.isEmpty()) {
                if (lineNo == text.split("\n", -1).length) {
                    continue; // the single trailing newline
                }
                throw new StatutoryResourceException(v.ruleId(), "blank line " + lineNo);
            }
            if (line.startsWith("#")) {
                if (line.startsWith("#param.")) {
                    int eq = line.indexOf('=');
                    if (eq < 0 || params.put(line.substring(7, eq), line.substring(eq + 1)) != null) {
                        throw new StatutoryResourceException(v.ruleId(), "malformed or duplicate parameter line: " + line);
                    }
                } else if (line.startsWith("#rule_id=")) declaredId = line.substring(9);
                else if (line.startsWith("#scheme=")) declaredScheme = line.substring(8);
                else if (line.startsWith("#format=")) declaredFormat = line.substring(8);
                continue;
            }
            if (header == null) {
                header = line;
                continue;
            }
            rows.add(line.split(",", -1));
        }
        if (!v.ruleId().equals(declaredId)) {
            throw new StatutoryResourceException(v.ruleId(), "resource declares rule_id " + declaredId);
        }
        if (!v.scheme().name().equals(declaredScheme)) {
            throw new StatutoryResourceException(v.ruleId(), "resource declares scheme " + declaredScheme);
        }
        if (!v.format().name().equals(declaredFormat)) {
            throw new StatutoryResourceException(v.ruleId(), "resource declares format " + declaredFormat);
        }
        if (!expectedHeader(v.format()).equals(header)) {
            throw new StatutoryResourceException(v.ruleId(), "unexpected column header: " + header);
        }
        int columns = expectedHeader(v.format()).split(",").length;
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i).length != columns) {
                throw new StatutoryResourceException(v.ruleId(), "data row " + (i + 1) + " has " + rows.get(i).length
                        + " columns, expected " + columns);
            }
        }
        return switch (v.format()) {
            case EPF_PART_A -> parseEpf(v, rows);
            case ACT4_PRE_SKBBK -> parseAct4Pre(v, rows);
            case ACT4_A1788_FIRST_PHASE -> parseAct4FirstPhase(v, rows);
            case EIS_ACT800 -> parseEis(v, rows);
            case PCB_MTD_TABLE_1 -> parsePcb(v, rows, params);
        };
    }

    private static String expectedHeader(RuleVersion.TableFormat f) {
        return switch (f) {
            case EPF_PART_A -> "row,over,upto,employer,employee,total";
            case ACT4_PRE_SKBBK -> "row,over,upto,first_employer,first_employee,second_employer";
            case ACT4_A1788_FIRST_PHASE -> "row,over,upto,p1_employer_invalidity,p1_employer_employment_injury,"
                    + "p1_employee_invalidity,p1_employee_non_employment_injury,p1_total,p4_employer_employment_injury,"
                    + "p4_employee_non_employment_injury,p4_total";
            case EIS_ACT800 -> "row,over,upto,each_side,total";
            case PCB_MTD_TABLE_1 -> "row,over,upto,m,rate,b_category_1_and_3,b_category_2";
        };
    }

    private static StatutoryRules.Epf parseEpf(RuleVersion v, List<String[]> rows) {
        List<EpfBand> bands = new ArrayList<>();
        BigDecimal prev = ZERO;
        for (int i = 0; i < rows.size(); i++) {
            String[] c = rows.get(i);
            int row = row(v, c[0], i);
            BigDecimal over = money(v, c[1], row), upto = money(v, c[2], row);
            BigDecimal employer = money(v, c[3], row), employee = money(v, c[4], row), total = money(v, c[5], row);
            contiguous(v, row, over, upto, prev);
            // Published structure: RM10 and RM20 first, then RM20-wide bands to RM5,000, then RM100-wide bands to RM20,000.
            BigDecimal expectedUpto = row == 1 ? dec("10.00") : row == 2 ? dec("20.00")
                    : row <= 251 ? dec("20.00").add(dec("20.00").multiply(BigDecimal.valueOf(row - 2)))
                    : dec("5000.00").add(dec("100.00").multiply(BigDecimal.valueOf(row - 251)));
            if (upto.compareTo(expectedUpto) != 0) {
                throw new StatutoryResourceException(v.ruleId(), "row " + row + " upper limit " + upto + ", expected " + expectedUpto);
            }
            for (BigDecimal share : List.of(employer, employee)) {
                if (share.stripTrailingZeros().scale() > 0) {
                    throw new StatutoryResourceException(v.ruleId(), "row " + row + " share is not a whole ringgit: " + share);
                }
            }
            if (employer.add(employee).compareTo(total) != 0) {
                throw new StatutoryResourceException(v.ruleId(), "row " + row + " total is not employer plus employee");
            }
            if (row == 1 && (employer.signum() != 0 || employee.signum() != 0)) {
                throw new StatutoryResourceException(v.ruleId(), "row 1 (the NIL band) must be zero");
            }
            bands.add(new EpfBand(row, over, upto, employer, employee, total));
            prev = upto;
        }
        if (bands.size() != 401 || prev.compareTo(EPF_CEILING) != 0) {
            throw new StatutoryResourceException(v.ruleId(), "expected 401 rows ending at RM20,000.00, found "
                    + bands.size() + " rows ending at " + prev);
        }
        return new StatutoryRules.Epf(v, bands);
    }

    private static StatutoryRules.Act4Pre parseAct4Pre(RuleVersion v, List<String[]> rows) {
        List<Act4PreBand> bands = new ArrayList<>();
        BigDecimal prev = ZERO;
        for (int i = 0; i < rows.size(); i++) {
            String[] c = rows.get(i);
            int row = row(v, c[0], i);
            BigDecimal over = money(v, c[1], row), upto = socialUpto(v, c[2], row, rows.size());
            contiguous65(v, row, over, upto, prev);
            bands.add(new Act4PreBand(row, over, upto, money(v, c[3], row), money(v, c[4], row), money(v, c[5], row)));
            prev = upto == null ? prev : upto;
        }
        ceilingRowMatches(v, bands.size(), bands.size() == 65 ? bands.get(63).firstEmployer().equals(bands.get(64).firstEmployer())
                && bands.get(63).firstEmployee().equals(bands.get(64).firstEmployee())
                && bands.get(63).secondEmployer().equals(bands.get(64).secondEmployer()) : false);
        return new StatutoryRules.Act4Pre(v, bands);
    }

    private static StatutoryRules.Act4FirstPhase parseAct4FirstPhase(RuleVersion v, List<String[]> rows) {
        List<Act4FirstPhaseBand> bands = new ArrayList<>();
        BigDecimal prev = ZERO;
        for (int i = 0; i < rows.size(); i++) {
            String[] c = rows.get(i);
            int row = row(v, c[0], i);
            BigDecimal over = money(v, c[1], row), upto = socialUpto(v, c[2], row, rows.size());
            contiguous65(v, row, over, upto, prev);
            BigDecimal[] m = new BigDecimal[8];
            for (int k = 0; k < 8; k++) {
                m[k] = money(v, c[3 + k], row);
            }
            if (m[0].add(m[1]).add(m[2]).add(m[3]).compareTo(m[4]) != 0) {
                throw new StatutoryResourceException(v.ruleId(), "row " + row + " Part I total is not the sum of its four shares");
            }
            if (m[5].add(m[6]).compareTo(m[7]) != 0) {
                throw new StatutoryResourceException(v.ruleId(), "row " + row + " Part IV total is not the sum of its two shares");
            }
            bands.add(new Act4FirstPhaseBand(row, over, upto, m[0], m[1], m[2], m[3], m[4], m[5], m[6], m[7]));
            prev = upto == null ? prev : upto;
        }
        boolean same = bands.size() == 65;
        if (same) {
            Act4FirstPhaseBand a = bands.get(63), b = bands.get(64);
            same = a.p1EmployerInvalidity().equals(b.p1EmployerInvalidity())
                    && a.p1EmployerEmploymentInjury().equals(b.p1EmployerEmploymentInjury())
                    && a.p1EmployeeInvalidity().equals(b.p1EmployeeInvalidity())
                    && a.p1EmployeeNonEmploymentInjury().equals(b.p1EmployeeNonEmploymentInjury())
                    && a.p4EmployerEmploymentInjury().equals(b.p4EmployerEmploymentInjury())
                    && a.p4EmployeeNonEmploymentInjury().equals(b.p4EmployeeNonEmploymentInjury());
        }
        ceilingRowMatches(v, bands.size(), same);
        return new StatutoryRules.Act4FirstPhase(v, bands);
    }

    private static StatutoryRules.Eis parseEis(RuleVersion v, List<String[]> rows) {
        List<EisBand> bands = new ArrayList<>();
        BigDecimal prev = ZERO;
        for (int i = 0; i < rows.size(); i++) {
            String[] c = rows.get(i);
            int row = row(v, c[0], i);
            BigDecimal over = money(v, c[1], row), upto = socialUpto(v, c[2], row, rows.size());
            contiguous65(v, row, over, upto, prev);
            BigDecimal each = money(v, c[3], row), total = money(v, c[4], row);
            if (each.add(each).compareTo(total) != 0) {
                throw new StatutoryResourceException(v.ruleId(), "row " + row + " total is not twice the share");
            }
            bands.add(new EisBand(row, over, upto, each, total));
            prev = upto == null ? prev : upto;
        }
        ceilingRowMatches(v, bands.size(), bands.size() == 65 && bands.get(63).eachSide().equals(bands.get(64).eachSide()));
        return new StatutoryRules.Eis(v, bands);
    }

    private static final java.util.Set<String> PCB_PARAMS = java.util.Set.of("specification_id", "specification_note", "category",
            "individual_deduction", "epf_qualifying_limit", "threshold", "rounding_increment");
    private static final Pattern SIGNED_MONEY = Pattern.compile("-?\\d{1,9}\\.\\d\\d");
    private static final Pattern RATE = Pattern.compile("0\\.\\d\\d");
    private static final String[] PCB_UPPER = {"20000.00", "35000.00", "50000.00", "70000.00", "100000.00", "400000.00", "600000.00", "2000000.00"};

    private static StatutoryRules.Pcb parsePcb(RuleVersion v, List<String[]> rows, java.util.Map<String, String> params) {
        if (!params.keySet().equals(PCB_PARAMS)) {
            throw new StatutoryResourceException(v.ruleId(), "parameters must be exactly " + PCB_PARAMS + " but are " + params.keySet());
        }
        if (params.get("specification_id").isBlank() || params.get("specification_note").isBlank()) {
            throw new StatutoryResourceException(v.ruleId(), "specification identity is blank");
        }
        int category;
        try {
            category = Integer.parseInt(params.get("category"));
        } catch (NumberFormatException e) {
            throw new StatutoryResourceException(v.ruleId(), "category is not an integer");
        }
        if (category != 1) {
            throw new StatutoryResourceException(v.ruleId(), "only Category 1 is supported, found " + category);
        }
        BigDecimal deduction = money(v, params.get("individual_deduction"), 0);
        BigDecimal limit = money(v, params.get("epf_qualifying_limit"), 0);
        BigDecimal threshold = money(v, params.get("threshold"), 0);
        BigDecimal increment = money(v, params.get("rounding_increment"), 0);
        if (deduction.signum() <= 0 || limit.signum() <= 0 || threshold.signum() <= 0 || increment.signum() <= 0) {
            throw new StatutoryResourceException(v.ruleId(), "parameters must be positive");
        }
        List<PcbBand> bands = new ArrayList<>();
        BigDecimal prev = null;
        for (int i = 0; i < rows.size(); i++) {
            String[] c = rows.get(i);
            int row = row(v, c[0], i);
            BigDecimal over = money(v, c[1], row);
            BigDecimal upto = c[2].isEmpty() ? null : money(v, c[2], row);
            BigDecimal m = money(v, c[3], row);
            if (!RATE.matcher(c[4]).matches()) {
                throw new StatutoryResourceException(v.ruleId(), "row " + row + " rate '" + c[4] + "' is not a two-decimal fraction");
            }
            if (!SIGNED_MONEY.matcher(c[5]).matches() || !SIGNED_MONEY.matcher(c[6]).matches()) {
                throw new StatutoryResourceException(v.ruleId(), "row " + row + " B value is not an exact-sen amount");
            }
            BigDecimal rate = new BigDecimal(c[4]);
            if (i == 0 ? over.compareTo(dec("5000.00")) != 0 : over.compareTo(prev) != 0) {
                throw new StatutoryResourceException(v.ruleId(), "row " + row + " starts after " + over + " (gap or overlap)");
            }
            if (m.compareTo(over) != 0) {
                throw new StatutoryResourceException(v.ruleId(), "row " + row + " M must equal the row's lower limit");
            }
            if (i < 8) {
                if (upto == null || upto.compareTo(dec(PCB_UPPER[i])) != 0) {
                    throw new StatutoryResourceException(v.ruleId(), "row " + row + " upper limit " + upto + ", expected " + PCB_UPPER[i]);
                }
            } else if (upto != null) {
                throw new StatutoryResourceException(v.ruleId(), "row 9 is the open top row and has no upper limit");
            }
            if (!bands.isEmpty() && rate.compareTo(bands.get(bands.size() - 1).rate()) <= 0) {
                throw new StatutoryResourceException(v.ruleId(), "row " + row + " rate does not increase");
            }
            bands.add(new PcbBand(row, over, upto, m, rate, new BigDecimal(c[5]), new BigDecimal(c[6])));
            prev = upto;
        }
        if (bands.size() != 9) {
            throw new StatutoryResourceException(v.ruleId(), "expected 9 rows, found " + bands.size());
        }
        return new StatutoryRules.Pcb(v, new StatutoryRules.PcbParameters(params.get("specification_id"), params.get("specification_note"),
                category, deduction, limit, threshold, increment), bands);
    }

    // ---- shared checks

    private static int row(RuleVersion v, String s, int index) {
        if (!ROW.matcher(s).matches() || Integer.parseInt(s) != index + 1) {
            throw new StatutoryResourceException(v.ruleId(), "row number '" + s + "' at position " + (index + 1)
                    + " is not the next consecutive row");
        }
        return index + 1;
    }

    private static BigDecimal money(RuleVersion v, String s, int row) {
        if (!MONEY.matcher(s).matches()) {
            throw new StatutoryResourceException(v.ruleId(), "row " + row + " value '" + s + "' is not an exact-sen amount");
        }
        return new BigDecimal(s);
    }

    private static BigDecimal dec(String s) {
        return new BigDecimal(s);
    }

    private static void contiguous(RuleVersion v, int row, BigDecimal over, BigDecimal upto, BigDecimal prevUpto) {
        if (over.compareTo(prevUpto) != 0) {
            throw new StatutoryResourceException(v.ruleId(), "row " + row + " starts after " + over
                    + " but the previous row ended at " + prevUpto + " (gap or overlap)");
        }
        if (upto.compareTo(over) <= 0) {
            throw new StatutoryResourceException(v.ruleId(), "row " + row + " upper limit is not above its lower limit");
        }
    }

    private static BigDecimal socialUpto(RuleVersion v, String s, int row, int rowCount) {
        if (row == 65 || row == rowCount) {
            if (!s.isEmpty() && row == 65) {
                throw new StatutoryResourceException(v.ruleId(), "row 65 is the ceiling row and has no upper limit");
            }
        }
        return s.isEmpty() ? null : money(v, s, row);
    }

    /** SOCSO and EIS: 65 rows, bands as published (RM30, 50, 70, 100, 140, 200, 300, then RM100 steps to RM6,000), row 65 open. */
    private static void contiguous65(RuleVersion v, int row, BigDecimal over, BigDecimal upto, BigDecimal prevUpto) {
        if (over.compareTo(prevUpto) != 0) {
            throw new StatutoryResourceException(v.ruleId(), "row " + row + " starts after " + over
                    + " but the previous row ended at " + prevUpto + " (gap or overlap)");
        }
        if (row <= 64 && upto == null) {
            throw new StatutoryResourceException(v.ruleId(), "row " + row + " has no upper limit");
        }
        if (row > 65) {
            throw new StatutoryResourceException(v.ruleId(), "more than 65 rows");
        }
        if (upto != null) {
            BigDecimal[] fixed = {dec("30.00"), dec("50.00"), dec("70.00"), dec("100.00"), dec("140.00"), dec("200.00")};
            BigDecimal expected = row <= 6 ? fixed[row - 1] : dec("200.00").add(dec("100.00").multiply(BigDecimal.valueOf(row - 6)));
            if (upto.compareTo(expected) != 0) {
                throw new StatutoryResourceException(v.ruleId(), "row " + row + " upper limit " + upto + ", expected " + expected);
            }
        }
    }

    private static void ceilingRowMatches(RuleVersion v, int rowCount, boolean ceilingEqualsRow64) {
        if (rowCount != 65) {
            throw new StatutoryResourceException(v.ruleId(), "expected 65 rows, found " + rowCount);
        }
        if (!ceilingEqualsRow64) {
            throw new StatutoryResourceException(v.ruleId(), "row 65 (above RM6,000) must carry the same amounts as row 64 (the ceiling)");
        }
    }
}
