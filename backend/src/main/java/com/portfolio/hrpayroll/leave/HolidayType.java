package com.portfolio.hrpayroll.leave;

/**
 * The type of a calendar entry (D-60). {@code UNCLASSIFIED} exists only for rows that predate typing; it can never be
 * chosen for a new entry. {@code STATUTORY_SUBSTITUTE} is derived by the system (D-61) and can never be chosen manually.
 */
public enum HolidayType {
    UNCLASSIFIED(false, false),
    MANDATORY(true, true),
    SELECTED_SIX(true, true),
    ADDITIONAL_FEDERAL(true, true),
    OPTIONAL_COMPANY_PAID(true, true),
    STATUTORY_SUBSTITUTE(false, false);

    private final boolean paidHoliday;
    private final boolean manuallySelectable;

    HolidayType(boolean paidHoliday, boolean manuallySelectable) {
        this.paidHoliday = paidHoliday;
        this.manuallySelectable = manuallySelectable;
    }

    /** True for the types that are a paid holiday in their own right and can need a D-61 replacement. */
    public boolean isPaidOrigin() {
        return paidHoliday;
    }

    /** True for the types an Admin may choose when adding or classifying an entry. */
    public boolean isManuallySelectable() {
        return manuallySelectable;
    }
}
