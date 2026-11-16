package com.portfolio.hrpayroll.payroll.calc;

import com.portfolio.hrpayroll.payroll.statutory.StatutoryRules;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRules.RuleVersionNotFoundException;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryTables.PcbBand;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Monthly tax deduction (PCB/MTD) for the supported profile, exactly as the LHDN 2026 computerized specification's
 * normal-remuneration formula (D-55-D-58): Malaysian tax resident, Category 1 (single, no dependants), RM9,000 individual
 * deduction, RM4,000 annual qualifying EPF limit, the published 2026 Table 1, cumulative year-to-date inputs, and no
 * prior-employer income, TP1 optional claims, zakat, disability, benefits in kind, value of living accommodation,
 * additional remuneration or special regime. SOCSO, EIS and SKBBK do not reduce PCB in this profile. Pure: no clock,
 * database, Spring context or randomness; exact {@link BigDecimal}, no {@code double}, {@code float} or
 * {@code MathContext}.
 *
 * <p>{@code monthly = ((P - M) x R + B - X) / (n + 1)} with
 * {@code P = (Y - K) + (Y1 - K1) + (Y2 - K2) x n - D} and {@code Y2 = Y1} (the specification's wording, which D-57
 * applies literally to joiners and leavers: no true-up and no refund). The result is truncated to two decimals, tested
 * against RM10 <em>before</em> any rounding (below RM10 is RM0.00), and otherwise rounded up to the next RM0.05 (D-58,
 * the official calculator's recorded behaviour, PB-09).
 *
 * <p>Readings that the specification does not state and the research record marks as inferences, applied here: K1 is
 * limited to the remaining annual qualifying amount; K2 is not evaluated when no month remains; a {@code P} at or below
 * RM5,000 has no tax; the Table 1 row limits mean "above the previous upper limit up to and including this one"; a
 * negative result is below RM10. Overtime paid with the month's wages is normal remuneration and belongs in {@code Y1}
 * but, being outside the EPF wage (D-50), not in {@code K1}.
 *
 * <p>Table 1 and the fixed parameters (individual deduction, EPF qualifying limit, RM10 threshold, five-sen step) come from
 * the versioned, checksummed PCB rule resource selected by wage month ({@link StatutoryRules#pcb}); no constant lives in
 * code. Out of scope and not guessed: the payment month and year (D-56) and reading the prior Paid runs for {@code Y},
 * {@code K} and {@code X} are orchestration. A wage month with no PCB rule version (including any year but 2026), an
 * undeclared or unsupported profile and a zero normal remuneration are returned as {@link Unsupported}.
 */
public final class PcbCalculator {
    private PcbCalculator() {}

    private static final BigDecimal ZERO = new BigDecimal("0.00");

    public enum Residency { RESIDENT, NOT_RESIDENT, NOT_DECLARED }

    public enum Marital { SINGLE, NOT_SINGLE, NOT_DECLARED }

    public enum Dependants { NONE, ONE_OR_MORE, NOT_DECLARED }

    /**
     * The declared tax profile. {@code outOfProfileItemsDeclaredNone} is an explicit declaration that none of prior-employer
     * income, TP1 optional claims, zakat, disability, benefits in kind, value of living accommodation, additional
     * remuneration or a special tax regime applies; undeclared is not "none" (D-24).
     */
    public record Profile(Residency residency, Marital marital, Dependants dependants, boolean outOfProfileItemsDeclaredNone) {
        public Profile {
            Objects.requireNonNull(residency, "residency");
            Objects.requireNonNull(marital, "marital");
            Objects.requireNonNull(dependants, "dependants");
        }

        public static Profile supported() {
            return new Profile(Residency.RESIDENT, Marital.SINGLE, Dependants.NONE, true);
        }
    }

    /**
     * Year-to-date values before the month (Y, K, X: from the immutable Paid prior months, supplied by the caller) and the
     * current month (Y1: basic payable plus approved overtime; K1: the employee EPF share for the month, before the annual
     * qualifying limit). Amounts are exact sen and non-negative; K may not exceed the limit or Y, nor K1 exceed Y1.
     */
    public record Facts(
            YearMonth wageMonth,
            Profile profile,
            BigDecimal accumulatedGross,
            BigDecimal accumulatedEpf,
            BigDecimal accumulatedPcb,
            BigDecimal currentGross,
            BigDecimal currentEpf) {
        public Facts {
            Objects.requireNonNull(wageMonth, "wageMonth");
            Objects.requireNonNull(profile, "profile");
            accumulatedGross = sen(accumulatedGross, "accumulatedGross");
            accumulatedEpf = sen(accumulatedEpf, "accumulatedEpf");
            accumulatedPcb = sen(accumulatedPcb, "accumulatedPcb");
            currentGross = sen(currentGross, "currentGross");
            currentEpf = sen(currentEpf, "currentEpf");
            if (accumulatedEpf.compareTo(accumulatedGross) > 0) {
                throw new IllegalArgumentException("Accumulated EPF exceeds accumulated gross remuneration");
            }
            if (currentEpf.compareTo(currentGross) > 0) {
                throw new IllegalArgumentException("Current EPF exceeds current gross remuneration");
            }
        }
    }

    public sealed interface Result permits Supported, Unsupported {
        YearMonth wageMonth();
    }

    public record Unsupported(YearMonth wageMonth, List<String> reasons) implements Result {
        public Unsupported {
            reasons = List.copyOf(reasons);
        }
    }

    /**
     * The PCB and every intermediate (D-49): n, the K1 actually used, K2, P, the Table 1 row (null when P is at or below
     * RM5,000), the exact annual tax, the exact month value before truncation as a ratio, its truncation, and the final
     * amount. {@code belowThreshold} is true when the truncated value is under RM10 and the PCB is therefore RM0.00.
     */
    public record Supported(
            YearMonth wageMonth,
            String ruleId,
            LocalDate effectiveFrom,
            String specificationId,
            int category,
            BigDecimal individualDeduction,
            BigDecimal epfQualifyingLimit,
            Facts facts,
            int remainingMonths,
            BigDecimal k1Used,
            BigDecimal k2,
            BigDecimal p,
            PcbBand band,
            BigDecimal annualTax,
            BigDecimal monthlyNumerator,
            int monthlyDivisor,
            BigDecimal monthlyTruncated,
            boolean belowThreshold,
            BigDecimal pcb)
            implements Result {}

    public static Result calculate(StatutoryRules rules, Facts f) {
        Objects.requireNonNull(rules, "rules");
        Objects.requireNonNull(f, "facts");
        List<String> reasons = new ArrayList<>();
        StatutoryRules.Pcb rule = null;
        try {
            rule = rules.pcb(f.wageMonth());
        } catch (RuleVersionNotFoundException e) {
            reasons.add(e.getMessage() + ": unsupported, no rule version is applied by default (D-49, D-55)");
        }
        Profile pr = f.profile();
        if (pr.residency() == Residency.NOT_DECLARED) reasons.add("Tax residency is not declared (D-24)");
        else if (pr.residency() != Residency.RESIDENT) reasons.add("Not a tax resident: outside the supported PCB profile (D-55)");
        if (pr.marital() == Marital.NOT_DECLARED) reasons.add("Marital status is not declared (D-24)");
        else if (pr.marital() != Marital.SINGLE) reasons.add("Not single (Category 1): outside the supported PCB profile (D-55)");
        if (pr.dependants() == Dependants.NOT_DECLARED) reasons.add("Dependants are not declared (D-24)");
        else if (pr.dependants() != Dependants.NONE) reasons.add("Has dependants: outside the supported PCB profile (D-55)");
        if (!pr.outOfProfileItemsDeclaredNone()) {
            reasons.add("Prior-employer income, TP1 claims, zakat, disability, benefits, additional remuneration and special regimes are not declared absent (D-24, D-55)");
        }
        if (f.currentGross().signum() == 0) {
            reasons.add("Normal remuneration for the month is zero: outside the supported formula (blocked earlier by D-52)");
        }
        if (!reasons.isEmpty()) {
            return new Unsupported(f.wageMonth(), reasons);
        }

        StatutoryRules.PcbParameters par = rule.parameters();
        BigDecimal limit = par.epfQualifyingLimit();
        if (f.accumulatedEpf().compareTo(limit) > 0) {
            throw new IllegalArgumentException("Accumulated EPF exceeds the " + limit + " annual qualifying amount");
        }
        int n = 12 - f.wageMonth().getMonthValue();
        BigDecimal y = f.accumulatedGross(), k = f.accumulatedEpf(), x = f.accumulatedPcb();
        BigDecimal y1 = f.currentGross();
        // K1 is limited to what is left of the annual qualifying amount.
        BigDecimal k1 = f.currentEpf().min(limit.subtract(k));
        // K2 = lower of K1 and the truncated even share of what is left over the remaining months; not evaluated when n = 0.
        BigDecimal k2 = n == 0 ? ZERO
                : k1.min(limit.subtract(k).subtract(k1).divide(BigDecimal.valueOf(n), 2, RoundingMode.DOWN));
        BigDecimal p = y.subtract(k)
                .add(y1.subtract(k1))
                .add(y1.subtract(k2).multiply(BigDecimal.valueOf(n)))
                .subtract(par.individualDeduction());

        PcbBand band = null;
        BigDecimal annual = ZERO;
        for (PcbBand b : rule.bands()) {
            if (b.contains(p)) {
                band = b;
                annual = p.subtract(b.m()).multiply(b.rate()).add(b.bCategory1And3());
                break;
            }
        }
        int divisor = n + 1;
        BigDecimal numerator = annual.subtract(x);
        BigDecimal truncated = numerator.divide(BigDecimal.valueOf(divisor), 2, RoundingMode.DOWN);
        boolean below = truncated.compareTo(par.threshold()) < 0;
        BigDecimal pcb = below ? ZERO
                : truncated.divide(par.roundingIncrement(), 0, RoundingMode.CEILING).multiply(par.roundingIncrement()).setScale(2);
        return new Supported(f.wageMonth(), rule.version().ruleId(), rule.version().effectiveFrom(), par.specificationId(),
                par.category(), par.individualDeduction(), limit, f, n, k1, k2, p, band, annual, numerator, divisor, truncated,
                below, pcb);
    }

    private static BigDecimal sen(BigDecimal v, String name) {
        Objects.requireNonNull(v, name);
        if (v.signum() < 0) {
            throw new IllegalArgumentException(name + " must not be negative");
        }
        if (v.stripTrailingZeros().scale() > 2) {
            throw new IllegalArgumentException(name + " is not an exact sen amount");
        }
        return v.setScale(2);
    }
}
