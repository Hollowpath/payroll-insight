package com.portfolio.hrpayroll.hostedauth;

import java.util.List;
import java.util.Optional;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cognitoidentityprovider.CognitoIdentityProviderClient;
import software.amazon.awssdk.services.cognitoidentityprovider.model.AdminCreateUserRequest;
import software.amazon.awssdk.services.cognitoidentityprovider.model.AdminCreateUserResponse;
import software.amazon.awssdk.services.cognitoidentityprovider.model.AdminDeleteUserRequest;
import software.amazon.awssdk.services.cognitoidentityprovider.model.AdminGetUserRequest;
import software.amazon.awssdk.services.cognitoidentityprovider.model.AdminGetUserResponse;
import software.amazon.awssdk.services.cognitoidentityprovider.model.AttributeType;
import software.amazon.awssdk.services.cognitoidentityprovider.model.CodeDeliveryFailureException;
import software.amazon.awssdk.services.cognitoidentityprovider.model.DeliveryMediumType;
import software.amazon.awssdk.services.cognitoidentityprovider.model.InvalidEmailRoleAccessPolicyException;
import software.amazon.awssdk.services.cognitoidentityprovider.model.InternalErrorException;
import software.amazon.awssdk.services.cognitoidentityprovider.model.InvalidParameterException;
import software.amazon.awssdk.services.cognitoidentityprovider.model.LimitExceededException;
import software.amazon.awssdk.services.cognitoidentityprovider.model.MessageActionType;
import software.amazon.awssdk.services.cognitoidentityprovider.model.NotAuthorizedException;
import software.amazon.awssdk.services.cognitoidentityprovider.model.TooManyRequestsException;
import software.amazon.awssdk.services.cognitoidentityprovider.model.UnsupportedUserStateException;
import software.amazon.awssdk.services.cognitoidentityprovider.model.UserLambdaValidationException;
import software.amazon.awssdk.services.cognitoidentityprovider.model.UserNotFoundException;
import software.amazon.awssdk.services.cognitoidentityprovider.model.UserStatusType;
import software.amazon.awssdk.services.cognitoidentityprovider.model.UsernameExistsException;

/**
 * Sends an Employee invitation through Amazon Cognito's admin API ({@code AdminCreateUser}); the user pool must use the e-mail address
 * as the sign-in name. The address is marked verified so the pool's verified-email recovery works from the first day. The pool's own
 * invitation message carries the temporary password and the person chooses their own on first sign-in.
 *
 * <p>The account's {@code sub} is its stable identity. Resends and cleanup address it by subject (a pool that signs in by e-mail also
 * accepts the subject as the admin username), never by address, so an edited address cannot reach or create another account. On a first
 * send, an address that already has an account is never taken over, in any state: the application fails closed and the owner reconciles it. A resend re-sends the invitation, which restarts the temporary password's
 * expiry. One attempt per call (no SDK retries): the caller decides whether to retry. A failure becomes a fixed code; the SDK
 * exception (which can carry service text and the address) is not kept or logged.
 */
public class CognitoInvitationProvider implements EmployeeInvitationProvider, AutoCloseable {
    private final CognitoIdentityProviderClient client;
    private final String userPoolId;

    public CognitoInvitationProvider(String region, String userPoolId, java.time.Duration timeout) {
        this(CognitoIdentityProviderClient.builder()
                .region(Region.of(region))
                .credentialsProvider(DefaultCredentialsProvider.create())
                .overrideConfiguration(c -> c.apiCallTimeout(timeout).apiCallAttemptTimeout(timeout).retryStrategy(AwsRetryStrategy.doNotRetry()))
                .build(), userPoolId);
    }

    /** For tests: an already-built (or stubbed) SDK client. */
    CognitoInvitationProvider(CognitoIdentityProviderClient client, String userPoolId) {
        this.client = client;
        this.userPoolId = userPoolId;
    }

    @Override
    public Invited invite(String email, String displayName) throws ProviderFailure {
        try {
            AdminCreateUserResponse created = client.adminCreateUser(AdminCreateUserRequest.builder()
                    .userPoolId(userPoolId)
                    .username(email)
                    .userAttributes(List.of(attribute("email", email), attribute("email_verified", "true"), attribute("name", displayName)))
                    .desiredDeliveryMediums(DeliveryMediumType.EMAIL)
                    .build());
            return invited(created.user() == null ? List.of() : created.user().attributes());
        } catch (UsernameExistsException exists) {
            throw new ProviderFailure(Failure.EXISTING_ACCOUNT);       // never adopted, never read, resent to or deleted: see the interface
        } catch (ProviderFailure e) {
            throw e;
        } catch (RuntimeException e) {
            throw classify(e);
        }
    }

    @Override
    public Invited resend(String subject) throws ProviderFailure {
        try {
            Invited existing = waitingAccount(subject);
            if (!existing.subject().equals(subject)) throw new ProviderFailure(Failure.IDENTITY_MISMATCH);
            client.adminCreateUser(AdminCreateUserRequest.builder()
                    .userPoolId(userPoolId)
                    .username(subject)
                    .messageAction(MessageActionType.RESEND)
                    .desiredDeliveryMediums(DeliveryMediumType.EMAIL)
                    .build());
            return existing;
        } catch (UnsupportedUserStateException e) {
            throw new ProviderFailure(Failure.NOT_PENDING);
        } catch (ProviderFailure e) {
            throw e;
        } catch (RuntimeException e) {
            throw classify(e);
        }
    }

    @Override
    public boolean discard(String subject) throws ProviderFailure {
        try {
            AdminGetUserResponse existing;
            try {
                existing = client.adminGetUser(AdminGetUserRequest.builder().userPoolId(userPoolId).username(subject).build());
            } catch (UserNotFoundException gone) {
                return false;
            }
            if (existing.userStatus() != UserStatusType.FORCE_CHANGE_PASSWORD) return false;       // someone already uses it: leave it
            if (!invited(existing.userAttributes()).subject().equals(subject)) return false;
            client.adminDeleteUser(AdminDeleteUserRequest.builder().userPoolId(userPoolId).username(subject).build());
            return true;
        } catch (ProviderFailure e) {
            throw e;
        } catch (RuntimeException e) {
            throw classify(e);
        }
    }

    /** The provider account behind this address or subject, which must still be waiting for its first sign-in. */
    private Invited waitingAccount(String usernameOrSubject) throws ProviderFailure {
        AdminGetUserResponse existing;
        try {
            existing = client.adminGetUser(AdminGetUserRequest.builder().userPoolId(userPoolId).username(usernameOrSubject).build());
        } catch (UserNotFoundException gone) {
            throw new ProviderFailure(Failure.PROVIDER_ACCOUNT_MISSING);
        }
        if (existing.userStatus() != UserStatusType.FORCE_CHANGE_PASSWORD) throw new ProviderFailure(Failure.NOT_PENDING);
        return invited(existing.userAttributes());
    }

    private static Invited invited(List<AttributeType> attributes) throws ProviderFailure {
        Optional<String> sub = attributes.stream().filter(a -> "sub".equals(a.name())).map(AttributeType::value).filter(v -> v != null && !v.isBlank()).findFirst();
        if (sub.isEmpty() || !SubjectFingerprint.validSubject(sub.get())) throw new ProviderFailure(Failure.NO_SUBJECT);
        return new Invited(sub.get());
    }

    static ProviderFailure classify(RuntimeException e) {
        if (e instanceof CodeDeliveryFailureException || e instanceof InvalidEmailRoleAccessPolicyException) return new ProviderFailure(Failure.DELIVERY_FAILED);
        if (e instanceof InvalidParameterException || e instanceof UserLambdaValidationException) return new ProviderFailure(Failure.REJECTED);
        if (e instanceof NotAuthorizedException) return new ProviderFailure(Failure.ACCESS_DENIED);
        if (e instanceof TooManyRequestsException || e instanceof LimitExceededException || e instanceof InternalErrorException) {
            return new ProviderFailure(Failure.UNAVAILABLE);
        }
        if (e instanceof AwsServiceException service) {
            int status = service.statusCode();
            String code = service.awsErrorDetails() == null ? "" : String.valueOf(service.awsErrorDetails().errorCode());
            if (status == 403 || code.contains("AccessDenied")) return new ProviderFailure(Failure.ACCESS_DENIED);
            if (status == 429 || status >= 500 || code.contains("TooManyRequests") || code.contains("LimitExceeded") || code.contains("Throttl")) {
                return new ProviderFailure(Failure.UNAVAILABLE);
            }
            return new ProviderFailure(Failure.REJECTED);
        }
        if (e instanceof SdkClientException) return new ProviderFailure(Failure.UNAVAILABLE);   // timeout, no route, no credentials
        return new ProviderFailure(Failure.UNAVAILABLE);
    }

    private static AttributeType attribute(String name, String value) {
        return AttributeType.builder().name(name).value(value).build();
    }

    @Override
    public void close() {
        client.close();
    }
}
