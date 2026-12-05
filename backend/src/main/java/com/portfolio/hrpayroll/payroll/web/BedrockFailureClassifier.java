package com.portfolio.hrpayroll.payroll.web;

import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.FailureCategory;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.FailureDetail;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.ProviderException;
import java.io.InterruptedIOException;
import java.net.http.HttpTimeoutException;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.ApiCallAttemptTimeoutException;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.services.bedrockruntime.model.AccessDeniedException;
import software.amazon.awssdk.services.bedrockruntime.model.ModelTimeoutException;
import software.amazon.awssdk.services.bedrockruntime.model.ServiceQuotaExceededException;
import software.amazon.awssdk.services.bedrockruntime.model.ThrottlingException;

/**
 * Turns a failure into a {@link ProviderException} from exception TYPES and the status, error code and request id of a service response, never
 * from message text (SDK messages can quote the request or the service's reply). Only validated {@link FailureDetail} values are kept; the
 * throwable itself is discarded by the caller. A {@link LocalCredentialFailure} means this JVM could not resolve credentials, so no request
 * was sent and there is no service response to describe.
 */
final class BedrockFailureClassifier {
    private BedrockFailureClassifier() {}

    /** Thrown by the credential wrapper when the default chain cannot produce credentials. Fixed message, no cause. */
    static final class LocalCredentialFailure extends RuntimeException {
        LocalCredentialFailure() {
            super("credential resolution failed", null, false, false);
        }
    }

    static ProviderException toException(Throwable failure) {
        FailureCategory category = null;
        AwsServiceException service = null;
        Throwable t = failure;
        for (int depth = 0; t != null && depth < 6; depth++, t = t.getCause()) {
            if (t instanceof LocalCredentialFailure) return new ProviderException(FailureCategory.CREDENTIALS_UNRESOLVED);
            if (service == null && t instanceof AwsServiceException s) service = s;
            if (category == null) category = classifyOne(t);
        }
        FailureDetail detail = service == null ? null : new FailureDetail(service.statusCode(),
                service.awsErrorDetails() == null ? null : service.awsErrorDetails().errorCode(), service.requestId());
        return new ProviderException(category == null ? FailureCategory.SERVICE_ERROR : category, detail);
    }

    private static FailureCategory classifyOne(Throwable t) {
        if (t instanceof ApiCallTimeoutException || t instanceof ApiCallAttemptTimeoutException || t instanceof ModelTimeoutException
                || t instanceof HttpTimeoutException || t instanceof java.net.SocketTimeoutException || t instanceof InterruptedIOException) {
            return FailureCategory.TIMEOUT;
        }
        if (t instanceof AccessDeniedException) return FailureCategory.CREDENTIALS_OR_PERMISSION;
        if (t instanceof ThrottlingException || t instanceof ServiceQuotaExceededException) return FailureCategory.THROTTLING;
        if (t instanceof AwsServiceException s) {
            if (s.isThrottlingException() || s.statusCode() == 429) return FailureCategory.THROTTLING;
            if (s.statusCode() == 401 || s.statusCode() == 403) return FailureCategory.CREDENTIALS_OR_PERMISSION;
            if (s.statusCode() == 408 || s.statusCode() == 504) return FailureCategory.TIMEOUT;
            return FailureCategory.SERVICE_ERROR;
        }
        return null;
    }
}
