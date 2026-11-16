package com.portfolio.hrpayroll.payroll.calc;

import java.time.LocalDate;
import java.util.Objects;

/**
 * An explicit contribution-history declaration for one Act (D-53), independent of any entity or table. Unknown is a
 * state, never a default: it is refused (as unsupported) whenever the outcome depends on it.
 */
public sealed interface ContributionHistory {
    /** No declaration exists. */
    record Unknown() implements ContributionHistory {}

    /** Declared: the employee has made no contribution under the Act before this employment. */
    record NoPriorContribution() implements ContributionHistory {}

    /** Declared: the employee's first contribution under the Act was payable on this date. */
    record FirstContribution(LocalDate date) implements ContributionHistory {
        public FirstContribution {
            Objects.requireNonNull(date, "date");
        }
    }

    static ContributionHistory unknown() {
        return new Unknown();
    }

    static ContributionHistory noPrior() {
        return new NoPriorContribution();
    }

    static ContributionHistory firstOn(LocalDate date) {
        return new FirstContribution(date);
    }
}
