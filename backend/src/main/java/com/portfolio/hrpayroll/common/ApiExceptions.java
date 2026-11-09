package com.portfolio.hrpayroll.common;

import java.util.Map;

/** Exceptions mapped to consistent problem responses by {@link GlobalExceptionHandler}. */
public final class ApiExceptions {
    private ApiExceptions() {}

    public static class NotFoundException extends RuntimeException {
        public NotFoundException(String message) { super(message); }
    }

    public static class ConflictException extends RuntimeException {
        private final Map<String, String> fieldErrors;
        public ConflictException(String message) { this(message, Map.of()); }
        public ConflictException(String message, Map<String, String> fieldErrors) {
            super(message);
            this.fieldErrors = fieldErrors;
        }
        public Map<String, String> fieldErrors() { return fieldErrors; }
    }

    public static class ValidationFailedException extends RuntimeException {
        private final Map<String, String> fieldErrors;
        public ValidationFailedException(Map<String, String> fieldErrors) {
            super("Validation failed");
            this.fieldErrors = fieldErrors;
        }
        public ValidationFailedException(String field, String message) { this(Map.of(field, message)); }
        public Map<String, String> fieldErrors() { return fieldErrors; }
    }
}
