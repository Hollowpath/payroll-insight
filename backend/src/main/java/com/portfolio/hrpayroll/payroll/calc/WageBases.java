package com.portfolio.hrpayroll.payroll.calc;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * The contribution wages of one payroll line (D-50). The EPF wage is the rounded basic payable only and excludes
 * overtime. The SOCSO, EIS and SKBBK wage is that basic payable plus approved overtime. Schedule rows are looked up on
 * these wages; nothing is prorated by days. Amounts must be exact sen and non-negative.
 */
public record WageBases(BigDecimal epfWage, BigDecimal socsoEisWage) {
    public WageBases {
        epfWage = sen(epfWage, "epfWage");
        socsoEisWage = sen(socsoEisWage, "socsoEisWage");
    }

    public static WageBases of(BigDecimal basicPayable, BigDecimal approvedOvertime) {
        BigDecimal basic = sen(basicPayable, "basicPayable");
        BigDecimal overtime = sen(approvedOvertime, "approvedOvertime");
        return new WageBases(basic, basic.add(overtime));
    }

    static BigDecimal sen(BigDecimal v, String name) {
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
