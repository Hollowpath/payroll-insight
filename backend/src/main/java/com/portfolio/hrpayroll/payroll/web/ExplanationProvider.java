package com.portfolio.hrpayroll.payroll.web;

import java.util.List;
import java.util.Set;

/**
 * The seam behind "Explain my pay". A provider is asked only to CHOOSE: which approved statement types apply and which approved evidence ids
 * support each. It never writes the text, the amounts or the links: the server renders those from the caller's authorized saved payslip.
 * The input is a minimal projection (pay month, component codes, saved amounts and fixed evidence ids): no name, employee or run identifier,
 * contact detail or raw snapshot. There is no provider bean by default, so the saved breakdown is the answer. A bean of this type, if one
 * is ever configured, is called only after the caller's own paid payslip has been authorized.
 */
public interface ExplanationProvider {
    /** Throws {@link ProviderException} (or any exception) on failure: the caller falls back to the saved breakdown and uses nothing from it. */
    Suggestion suggest(Input input) throws ProviderException;

    /** One saved figure the provider may cite: a fixed evidence id, its component code and the exact saved amount. */
    record Evidence(String id, String code, String amount) {}

    /** The whole input: the pay month, the approved statement types and the approved evidence. */
    record Input(String wageMonth, Set<String> statementTypes, List<Evidence> evidence) {}

    /** One structured choice. {@code type} is meant to be one of the approved types; it is validated, never trusted. */
    record Choice(String type, List<String> evidenceIds) {}

    record Suggestion(List<Choice> choices) {}

    class ProviderException extends Exception {
        public ProviderException(String message) {
            super(message);
        }
    }
}
