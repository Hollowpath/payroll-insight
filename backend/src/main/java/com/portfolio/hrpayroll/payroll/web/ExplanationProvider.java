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

    /** The label shown with an answer built from this provider's accepted choices. A real model provider overrides it to say so. */
    default String acceptedLabel() {
        return "Provider-assisted explanation — a provider chose which saved figures to show. The wording, amounts and links come from your saved payslip.";
    }

    /** The label shown with the saved breakdown after this provider was asked but its answer was not used. */
    default String fallbackLabel() {
        return "Saved breakdown — a provider was asked but its answer was not used.";
    }

    /** One saved figure the provider may cite: a fixed evidence id, its component code and the exact saved amount. */
    record Evidence(String id, String code, String amount) {}

    /** The whole input: the pay month, the approved statement types and the approved evidence. */
    record Input(String wageMonth, Set<String> statementTypes, List<Evidence> evidence) {}

    /** One structured choice. {@code type} is meant to be one of the approved types; it is validated, never trusted. */
    record Choice(String type, List<String> evidenceIds) {}

    record Suggestion(List<Choice> choices) {}

    /**
     * Why a provider attempt did not produce usable output: a fixed, closed set, safe to log. Derived from exception types and known response
     * states, never from message text. {@code UNCLASSIFIED} covers everything else (a busy provider, a failing test fake, an unknown bug).
     */
    enum FailureCategory {
        CREDENTIALS_UNRESOLVED("local credential resolution failed"),          // this JVM could not obtain credentials: no request reached AWS
        CREDENTIALS_OR_PERMISSION("credentials or permission refused"),       // AWS answered and refused
        TIMEOUT("provider timed out"),
        THROTTLING("provider throttled"),
        SERVICE_ERROR("Bedrock service error"),
        INCOMPLETE_RESPONSE("incomplete response"),
        INVALID_JSON("invalid response JSON"),
        REJECTED_EVIDENCE("rejected evidence"),
        UNCLASSIFIED("provider error");

        private final String message;

        FailureCategory(String message) {
            this.message = message;
        }

        String message() {
            return message;
        }
    }

    /**
     * The only service-response facts ever kept from a failure, each validated on construction whatever its source: a numeric HTTP status, an
     * AWS error code from a fixed allowlist, and a bounded request id of letters, digits and hyphens. Anything else becomes null.
     */
    record FailureDetail(Integer httpStatus, String errorCode, String requestId) {
        static final Set<String> KNOWN_CODES = Set.of("AccessDeniedException", "ExpiredTokenException", "UnrecognizedClientException",
                "InvalidSignatureException", "IncompleteSignature", "MissingAuthenticationToken", "InvalidClientTokenId", "ThrottlingException",
                "TooManyRequestsException", "ServiceQuotaExceededException", "ModelTimeoutException", "ModelNotReadyException",
                "ModelErrorException", "ValidationException", "ResourceNotFoundException", "InternalServerException",
                "ServiceUnavailableException", "RequestTimeout");
        private static final java.util.regex.Pattern REQUEST_ID = java.util.regex.Pattern.compile("[A-Za-z0-9-]{8,64}");

        public FailureDetail {
            httpStatus = httpStatus != null && httpStatus >= 100 && httpStatus <= 599 ? httpStatus : null;
            errorCode = errorCode != null && KNOWN_CODES.contains(errorCode) ? errorCode : null;
            requestId = requestId != null && REQUEST_ID.matcher(requestId).matches() ? requestId : null;
        }

        boolean isEmpty() {
            return httpStatus == null && errorCode == null && requestId == null;
        }

        /** ", httpStatus=403, errorCode=AccessDeniedException, requestId=..." for the parts present; safe by construction. */
        String describe() {
            return (httpStatus == null ? "" : ", httpStatus=" + httpStatus) + (errorCode == null ? "" : ", errorCode=" + errorCode)
                    + (requestId == null ? "" : ", requestId=" + requestId);
        }
    }

    /** A failed attempt. The message is fixed text per category (or a fixed phrase for UNCLASSIFIED); it never carries SDK, prompt or reply text. */
    class ProviderException extends Exception {
        private final FailureCategory category;
        private final FailureDetail detail;

        public ProviderException(String message) {
            super(message);
            this.category = FailureCategory.UNCLASSIFIED;
            this.detail = null;
        }

        public ProviderException(FailureCategory category) {
            this(category, null);
        }

        public ProviderException(FailureCategory category, FailureDetail detail) {
            super(category.message());
            this.category = category;
            this.detail = detail == null || detail.isEmpty() ? null : detail;
        }

        /** Validated service-response facts, or null (always null for a local failure). */
        public FailureDetail detail() {
            return detail;
        }

        public FailureCategory category() {
            return category;
        }
    }
}
