package com.portfolio.hrpayroll.payroll.calc;

import com.portfolio.hrpayroll.payroll.statutory.RuleVersion;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRules;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRules.RuleVersionNotFoundException;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryTables;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryTables.Act4FirstPhaseBand;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryTables.Act4PreBand;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryTables.EisBand;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryTables.EpfBand;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Pure EPF, SOCSO, EIS and SKBBK contributions for one payroll line (D-25, D-26, D-49-D-54). No clock, database, Spring
 * context or randomness; exact {@link BigDecimal} only, and every amount is a published table value with no further
 * rounding (D-54). Anything the sources and decisions do not settle is returned as {@link Unsupported} with the reasons,
 * never guessed: the whole 60th-birthday month onward (D-26), a zero contribution wage or an EPF wage above RM20,000
 * (D-52), history-dependent outcomes with unknown history (D-53), and wage months with no rule version.
 *
 * <p>Supported population (D-25): Malaysian citizen, Part A (below 60), single employer, continuously enrolled in SKBBK.
 * Part E, Part C, non-citizen parts, SKBBK opt-out and the SKBBK Second and Third Phases are not represented.
 *
 * <p>History rules (D-53). SOCSO second category applies to an employee who had reached 55 with no Act 4 contribution
 * before 55; EIS does not apply to an employee who had reached 57 with no Act 800 contribution before 57. "Reached" is
 * tested on the join date: an employee younger than 55 (57) on the join date is first category (EIS-liable) whatever the
 * history, so history is outcome-relevant, and required, only from that age.
 */
public final class StatutoryCalculator {
    private StatutoryCalculator() {}

    public static final int SOCSO_SECOND_CATEGORY_AGE = 55;
    public static final int EIS_EXEMPTION_AGE = 57;
    public static final int UNSUPPORTED_FROM_AGE = 60;
    public static final int MINIMUM_AGE = 18;

    /** Everything the calculation needs, as plain typed values. */
    public record Facts(
            YearMonth wageMonth,
            LocalDate dateOfBirth,
            LocalDate joinDate,
            BigDecimal basicPayable,
            BigDecimal approvedOvertime,
            ContributionHistory act4History,
            ContributionHistory act800History) {
        public Facts {
            Objects.requireNonNull(wageMonth, "wageMonth");
            Objects.requireNonNull(dateOfBirth, "dateOfBirth");
            Objects.requireNonNull(joinDate, "joinDate");
            Objects.requireNonNull(act4History, "act4History");
            Objects.requireNonNull(act800History, "act800History");
            if (!dateOfBirth.isBefore(joinDate)) {
                throw new IllegalArgumentException("Date of birth must be before the join date");
            }
            if (joinDate.isAfter(wageMonth.atEndOfMonth())) {
                throw new IllegalArgumentException("The employee joins after the wage month");
            }
            basicPayable = WageBases.sen(basicPayable, "basicPayable");
            approvedOvertime = WageBases.sen(approvedOvertime, "approvedOvertime");
        }
    }

    public sealed interface Result permits Supported, Unsupported {
        YearMonth wageMonth();
    }

    /** At least one reason; no amount is offered. */
    public record Unsupported(YearMonth wageMonth, List<String> reasons) implements Result {
        public Unsupported {
            reasons = List.copyOf(reasons);
        }
    }

    public record Supported(YearMonth wageMonth, WageBases wageBases, Epf epf, Socso socso, Skbbk skbbk, Eis eis)
            implements Result {}

    /** EPF Third Schedule Part A row used. A positive wage in the NIL band gives employer and employee 0.00. */
    public record Epf(
            String ruleId,
            LocalDate effectiveFrom,
            String part,
            BigDecimal wage,
            BigDecimal ceiling,
            int row,
            BigDecimal over,
            BigDecimal upto,
            BigDecimal employer,
            BigDecimal employee,
            BigDecimal total) {}

    public enum Regime { PRE_SKBBK, SKBBK_FIRST_PHASE }

    public enum Category { FIRST, SECOND }

    /**
     * Act 4 contribution. {@code phase} is "FIRST" for {@link Regime#SKBBK_FIRST_PHASE} and null before SKBBK. The employee
     * amount here is the invalidity share only; the SKBBK share is in {@link Skbbk}. {@code upto} is null on the ceiling row.
     */
    public record Socso(
            String ruleId,
            LocalDate effectiveFrom,
            Regime regime,
            String phase,
            Category category,
            BigDecimal wage,
            BigDecimal ceiling,
            boolean ceilingApplied,
            int row,
            BigDecimal over,
            BigDecimal upto,
            BigDecimal employer,
            BigDecimal employee) {}

    /** Employee-only SKBBK share; {@code applicable} is false (amount 0.00) in the pre-SKBBK regime. The employer pays none. */
    public record Skbbk(boolean applicable, String ruleId, String phase, int row, BigDecimal employee) {}

    public sealed interface Eis permits EisApplicable, EisExempt {
        String ruleId();
    }

    public record EisApplicable(
            String ruleId,
            LocalDate effectiveFrom,
            BigDecimal wage,
            BigDecimal ceiling,
            boolean ceilingApplied,
            int row,
            BigDecimal over,
            BigDecimal upto,
            BigDecimal employer,
            BigDecimal employee)
            implements Eis {}

    /** Not liable (Act 800 Second Schedule item 9 as read in the research record): no amount, with the reason. */
    public record EisExempt(String ruleId, LocalDate effectiveFrom, String reason) implements Eis {}

    public static Result calculate(StatutoryRules rules, Facts f) {
        Objects.requireNonNull(rules, "rules");
        Objects.requireNonNull(f, "facts");
        List<String> reasons = new ArrayList<>();
        YearMonth month = f.wageMonth();

        if (!month.isBefore(YearMonth.from(f.dateOfBirth().plusYears(UNSUPPORTED_FROM_AGE)))) {
            reasons.add("The wage month is the month of the 60th birthday or later: unsupported (D-26)");
        }
        if (f.joinDate().isBefore(f.dateOfBirth().plusYears(MINIMUM_AGE))) {
            reasons.add("The employee was under 18 on the join date: outside the supported population");
        }
        WageBases bases = WageBases.of(f.basicPayable(), f.approvedOvertime());
        if (bases.epfWage().signum() == 0) {
            reasons.add("The EPF contribution wage is zero: unsupported (D-52)");
        }
        if (bases.socsoEisWage().signum() == 0) {
            reasons.add("The SOCSO/EIS contribution wage is zero: unsupported (D-52)");
        }
        if (bases.epfWage().compareTo(RULE_EPF_CEILING) > 0) {
            reasons.add("The EPF-liable wage exceeds RM20,000.00: unsupported (D-52)");
        }

        Category category = socsoCategory(f, reasons);
        boolean eisApplies = eisApplies(f, reasons);

        StatutoryRules.Epf epfRule = pick(() -> rules.epf(month), reasons);
        StatutoryRules.Loaded act4Rule = pick(() -> rules.act4(month), reasons);
        StatutoryRules.Eis eisRule = pick(() -> rules.eis(month), reasons);

        if (!reasons.isEmpty()) {
            return new Unsupported(month, reasons);
        }

        Epf epf = epf(epfRule, bases.epfWage());
        Object[] act4 = act4(act4Rule, category, bases.socsoEisWage());
        Eis eis = eisApplies
                ? eis(eisRule, bases.socsoEisWage())
                : new EisExempt(eisRule.version().ruleId(), eisRule.version().effectiveFrom(),
                        "Reached 57 with no Act 800 contribution before 57 (D-53)");
        return new Supported(month, bases, epf, (Socso) act4[0], (Skbbk) act4[1], eis);
    }

    private static final BigDecimal RULE_EPF_CEILING = new BigDecimal("20000.00");
    private static final BigDecimal SOCIAL_CEILING = new BigDecimal("6000.00");

    private static <T> T pick(java.util.function.Supplier<T> s, List<String> reasons) {
        try {
            return s.get();
        } catch (RuleVersionNotFoundException e) {
            reasons.add(e.getMessage() + ": unsupported, no rule version is applied by default");
            return null;
        }
    }

    private static Category socsoCategory(Facts f, List<String> reasons) {
        LocalDate threshold = f.dateOfBirth().plusYears(SOCSO_SECOND_CATEGORY_AGE);
        if (f.joinDate().isBefore(threshold)) {
            return Category.FIRST;
        }
        return switch (f.act4History()) {
            case ContributionHistory.Unknown u -> {
                reasons.add("Act 4 contribution history is unknown and decides the SOCSO category (employee had reached 55 on joining): unsupported (D-53)");
                yield null;
            }
            case ContributionHistory.NoPriorContribution n -> Category.SECOND;
            case ContributionHistory.FirstContribution c -> c.date().isBefore(threshold) ? Category.FIRST : Category.SECOND;
        };
    }

    private static boolean eisApplies(Facts f, List<String> reasons) {
        LocalDate threshold = f.dateOfBirth().plusYears(EIS_EXEMPTION_AGE);
        if (f.joinDate().isBefore(threshold)) {
            return true;
        }
        return switch (f.act800History()) {
            case ContributionHistory.Unknown u -> {
                reasons.add("Act 800 contribution history is unknown and decides EIS liability (employee had reached 57 on joining): unsupported (D-53)");
                yield true;
            }
            case ContributionHistory.NoPriorContribution n -> false;
            case ContributionHistory.FirstContribution c -> c.date().isBefore(threshold);
        };
    }

    private static Epf epf(StatutoryRules.Epf rule, BigDecimal wage) {
        EpfBand b = StatutoryTables.find(rule.bands(), wage)
                .orElseThrow(() -> new IllegalStateException("No EPF band for " + wage));
        RuleVersion v = rule.version();
        return new Epf(v.ruleId(), v.effectiveFrom(), "A", wage, RULE_EPF_CEILING, b.row(), b.over(), b.upto(),
                b.employer(), b.employee(), b.total());
    }

    private static Eis eis(StatutoryRules.Eis rule, BigDecimal wage) {
        EisBand b = StatutoryTables.find(rule.bands(), wage)
                .orElseThrow(() -> new IllegalStateException("No EIS band for " + wage));
        RuleVersion v = rule.version();
        return new EisApplicable(v.ruleId(), v.effectiveFrom(), wage, SOCIAL_CEILING, wage.compareTo(SOCIAL_CEILING) > 0,
                b.row(), b.over(), b.upto(), b.eachSide(), b.eachSide());
    }

    /** Returns {Socso, Skbbk}. */
    private static Object[] act4(StatutoryRules.Loaded rule, Category category, BigDecimal wage) {
        RuleVersion v = rule.version();
        boolean ceilingApplied = wage.compareTo(SOCIAL_CEILING) > 0;
        BigDecimal zero = new BigDecimal("0.00");
        if (rule instanceof StatutoryRules.Act4Pre pre) {
            Act4PreBand b = StatutoryTables.find(pre.bands(), wage)
                    .orElseThrow(() -> new IllegalStateException("No Act 4 band for " + wage));
            BigDecimal employer = category == Category.FIRST ? b.firstEmployer() : b.secondEmployer();
            BigDecimal employee = category == Category.FIRST ? b.firstEmployee() : zero;
            return new Object[] {
                new Socso(v.ruleId(), v.effectiveFrom(), Regime.PRE_SKBBK, null, category, wage, SOCIAL_CEILING,
                        ceilingApplied, b.row(), b.over(), b.upto(), employer, employee),
                new Skbbk(false, null, null, b.row(), zero)
            };
        }
        StatutoryRules.Act4FirstPhase fp = (StatutoryRules.Act4FirstPhase) rule;
        Act4FirstPhaseBand b = StatutoryTables.find(fp.bands(), wage)
                .orElseThrow(() -> new IllegalStateException("No Act 4 band for " + wage));
        BigDecimal employer = category == Category.FIRST
                ? b.p1EmployerInvalidity().add(b.p1EmployerEmploymentInjury())
                : b.p4EmployerEmploymentInjury();
        BigDecimal employee = category == Category.FIRST ? b.p1EmployeeInvalidity() : zero;
        BigDecimal skbbk = category == Category.FIRST ? b.p1EmployeeNonEmploymentInjury() : b.p4EmployeeNonEmploymentInjury();
        return new Object[] {
            new Socso(v.ruleId(), v.effectiveFrom(), Regime.SKBBK_FIRST_PHASE, "FIRST", category, wage, SOCIAL_CEILING,
                    ceilingApplied, b.row(), b.over(), b.upto(), employer, employee),
            new Skbbk(true, v.ruleId(), "FIRST", b.row(), skbbk)
        };
    }
}
