package com.portfolio.hrpayroll.payroll.web;

import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.FailureCategory;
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
 * Maps a failure to a {@link FailureCategory} from exception TYPES and the HTTP status of a service response, never from message text (SDK
 * messages can quote the request or the service's reply). The throwable is inspected and then discarded by the caller.
 */
final class BedrockFailureClassifier {
    private BedrockFailureClassifier() {}

    static FailureCategory classify(Throwable failure) {
        Throwable t = failure;
        for (int depth = 0; t != null && depth < 6; depth++, t = t.getCause()) {
            FailureCategory c = classifyOne(t);
            if (c != null) return c;
        }
        return FailureCategory.SERVICE_ERROR;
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
