package com.portfolio.hrpayroll.payroll.statutory;

import com.portfolio.hrpayroll.payroll.statutory.StatutoryTables.Act4FirstPhaseBand;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryTables.Act4PreBand;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryTables.EisBand;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryTables.EpfBand;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryTables.PcbBand;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * An immutable, validated set of loaded rule versions. A wage month selects, for each scheme, the newest version that
 * starts on or before it; a version with no end is active until a later version supersedes it, and one with an explicit
 * end leaves a gap after it. Where there is no such version, or the selected one has ended, the lookup fails with
 * {@link RuleVersionNotFoundException} and nothing falls back to an older version (D-49, D-51).
 */
public final class StatutoryRules {

    public sealed interface Loaded permits Epf, Act4Pre, Act4FirstPhase, Eis, Pcb {
        RuleVersion version();
    }

    public record Epf(RuleVersion version, List<EpfBand> bands) implements Loaded {
        public Epf {
            bands = List.copyOf(bands);
        }
    }

    public record Act4Pre(RuleVersion version, List<Act4PreBand> bands) implements Loaded {
        public Act4Pre {
            bands = List.copyOf(bands);
        }
    }

    public record Act4FirstPhase(RuleVersion version, List<Act4FirstPhaseBand> bands) implements Loaded {
        public Act4FirstPhase {
            bands = List.copyOf(bands);
        }
    }

    public record Eis(RuleVersion version, List<EisBand> bands) implements Loaded {
        public Eis {
            bands = List.copyOf(bands);
        }
    }

    /** The fixed parameters of the PCB specification, read from the versioned resource (not code constants). */
    public record PcbParameters(String specificationId, String specificationNote, int category,
                                java.math.BigDecimal individualDeduction, java.math.BigDecimal epfQualifyingLimit,
                                java.math.BigDecimal threshold, java.math.BigDecimal roundingIncrement) {}

    public record Pcb(RuleVersion version, PcbParameters parameters, List<PcbBand> bands) implements Loaded {
        public Pcb {
            bands = List.copyOf(bands);
        }
    }

    private final List<Loaded> loaded;
    private final Map<RuleVersion.Scheme, List<Loaded>> byScheme = new EnumMap<>(RuleVersion.Scheme.class);

    private StatutoryRules(List<Loaded> loaded) {
        this.loaded = List.copyOf(loaded);
        for (RuleVersion.Scheme s : RuleVersion.Scheme.values()) {
            byScheme.put(s, this.loaded.stream()
                    .filter(l -> l.version().scheme() == s)
                    .sorted(Comparator.comparing(l -> l.version().effectiveFrom()))
                    .toList());
        }
    }

    /** Rejects duplicate identifiers and overlapping effective periods within a scheme. */
    public static StatutoryRules of(List<Loaded> loaded) {
        Set<String> ids = new HashSet<>();
        for (Loaded l : loaded) {
            if (!ids.add(l.version().ruleId())) {
                throw new StatutoryResourceException(l.version().ruleId(), "duplicate rule identifier");
            }
        }
        StatutoryRules rules = new StatutoryRules(new ArrayList<>(loaded));
        for (List<Loaded> perScheme : rules.byScheme.values()) {
            for (int i = 1; i < perScheme.size(); i++) {
                RuleVersion prev = perScheme.get(i - 1).version();
                RuleVersion next = perScheme.get(i).version();
                if (prev.effectiveFrom().equals(next.effectiveFrom())) {
                    throw new StatutoryResourceException(next.ruleId(),
                            "starts in the same month as " + prev.ruleId() + " for scheme " + next.scheme());
                }
                // An open-ended version (no effective_to) is active until a later version supersedes it; only an
                // explicit end that reaches into the next version's first month is an overlap.
                if (prev.effectiveTo() != null && !prev.effectiveTo().isBefore(next.effectiveFrom())) {
                    throw new StatutoryResourceException(next.ruleId(),
                            "effective period overlaps " + prev.ruleId() + " for scheme " + next.scheme());
                }
            }
        }
        return rules;
    }

    public List<RuleVersion> versions() {
        return loaded.stream().map(Loaded::version).toList();
    }

    public Epf epf(YearMonth wageMonth) {
        return (Epf) select(RuleVersion.Scheme.EPF, wageMonth);
    }

    /** The Act 4 schedule for the month: {@link Act4Pre} to May 2026, {@link Act4FirstPhase} from June 2026. */
    public Loaded act4(YearMonth wageMonth) {
        return select(RuleVersion.Scheme.SOCSO, wageMonth);
    }

    public Eis eis(YearMonth wageMonth) {
        return (Eis) select(RuleVersion.Scheme.EIS, wageMonth);
    }

    public Pcb pcb(YearMonth wageMonth) {
        return (Pcb) select(RuleVersion.Scheme.PCB, wageMonth);
    }

    /**
     * The newest version starting on or before the wage month. If it has an explicit end before the month the month is
     * in a gap: there is no version, and an older version is never used instead (D-49, D-51).
     */
    private Loaded select(RuleVersion.Scheme scheme, YearMonth wageMonth) {
        List<Loaded> candidates = byScheme.get(scheme);
        for (int i = candidates.size() - 1; i >= 0; i--) {
            RuleVersion v = candidates.get(i).version();
            if (v.effectiveFrom().isAfter(wageMonth.atDay(1))) {
                continue;
            }
            if (v.effectiveTo() != null && wageMonth.atEndOfMonth().isAfter(v.effectiveTo())) {
                break;
            }
            return candidates.get(i);
        }
        throw new RuleVersionNotFoundException(scheme, wageMonth);
    }

    public static final class RuleVersionNotFoundException extends RuntimeException {
        public RuleVersionNotFoundException(RuleVersion.Scheme scheme, YearMonth wageMonth) {
            super("No " + scheme + " rule version covers wage month " + wageMonth);
        }
    }

    public static final class StatutoryResourceException extends RuntimeException {
        public StatutoryResourceException(String ruleId, String message) {
            super("Statutory rule " + ruleId + ": " + message);
        }
    }
}
