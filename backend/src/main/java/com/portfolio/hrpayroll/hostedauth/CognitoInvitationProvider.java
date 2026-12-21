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
import software.amazon.awssdk.services.cognitoidentityprovider.model.AdminDisableUserRequest;
import software.amazon.awssdk.services.cognitoidentityprovider.model.AdminEnableUserRequest;
import software.amazon.awssdk.services.cognitoidentityprovider.model.AdminResetUserPasswordRequest;
import software.amazon.awssdk.services.cognitoidentityprovider.model.AdminUpdateUserAttributesRequest;
import software.amazon.awssdk.services.cognitoidentityprovider.model.AdminUserGlobalSignOutRequest;
import software.amazon.awssdk.services.cognitoidentityprovider.model.AliasExistsException;
import software.amazon.awssdk.services.cognitoidentityprovider.model.CodeMismatchException;
import software.amazon.awssdk.services.cognitoidentityprovider.model.ExpiredCodeException;
import software.amazon.awssdk.services.cognitoidentityprovider.model.VerifyUserAttributeRequest;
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
 * <p>The account's {@code sub} is its stable identity. Lookups and cleanup address it by subject (a pool that signs in by e-mail also
 * accepts the subject as the admin username for {@code AdminGetUser}/{@code AdminDeleteUser}), so an edited address on the employee record
 * cannot reach or create another account. Live Cognito rejects the subject as the username of a RESEND, so a resend reads the pending
 * account by subject, takes the sign-in e-mail from that account (never from the employee record), sends the RESEND to it, and fails
 * closed unless the subject that comes back is the one asked for. On a first
 * send, an address that already has an account is never taken over, in any state: the application fails closed and the owner reconciles it. A resend re-sends the invitation, which restarts the temporary password's
 * expiry. One attempt per call (no SDK retries): the caller decides whether to retry. A failure becomes a fixed code; the SDK
 * exception (which can carry service text and the address) is not kept or logged.
 */
public class CognitoInvitationProvider implements EmployeeInvitationProvider, AccountProvider, AutoCloseable {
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
            // Cognito accepts the subject for AdminGetUser but rejects it as the username of a RESEND (InvalidParameterException), so the
            // sign-in name is resolved from the pending account that this subject owns, and the subject is verified again on the way back.
            AdminGetUserResponse found = waitingUser(subject);
            Invited existing = invited(found.userAttributes());
            if (!existing.subject().equals(subject)) throw new ProviderFailure(Failure.IDENTITY_MISMATCH);
            String email = found.userAttributes().stream().filter(a -> "email".equals(a.name())).map(AttributeType::value)
                    .filter(v -> v != null && !v.isBlank()).findFirst().orElseThrow(() -> new ProviderFailure(Failure.REJECTED));
            boolean verified = found.userAttributes().stream().anyMatch(a -> "email_verified".equals(a.name()) && "true".equalsIgnoreCase(a.value()));
            if (!verified) throw new ProviderFailure(Failure.REJECTED);       // an unverified address is never trusted as the destination
            // The address must resolve, in the pool, to this same pending account before anything is sent to it.
            AdminGetUserResponse byAddress;
            try {
                byAddress = client.adminGetUser(AdminGetUserRequest.builder().userPoolId(userPoolId).username(email).build());
            } catch (UserNotFoundException gone) {
                throw new ProviderFailure(Failure.IDENTITY_MISMATCH);
            }
            if (byAddress.userStatus() != UserStatusType.FORCE_CHANGE_PASSWORD) throw new ProviderFailure(Failure.NOT_PENDING);
            if (!invited(byAddress.userAttributes()).subject().equals(subject)) throw new ProviderFailure(Failure.IDENTITY_MISMATCH);
            AdminCreateUserResponse sent = client.adminCreateUser(AdminCreateUserRequest.builder()
                    .userPoolId(userPoolId)
                    .username(email)
                    .messageAction(MessageActionType.RESEND)
                    .desiredDeliveryMediums(DeliveryMediumType.EMAIL)
                    .build());
            Invited reached = invited(sent.user() == null ? List.of() : sent.user().attributes());
            if (!reached.subject().equals(subject)) throw new ProviderFailure(Failure.IDENTITY_MISMATCH);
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

    // ---- AccountProvider: an existing person's account, always by subject ---------------------------------------------------

    @Override
    public Account describe(String subject) throws ProviderFailure {
        try {
            AdminGetUserResponse u = client.adminGetUser(AdminGetUserRequest.builder().userPoolId(userPoolId).username(subject).build());
            String email = u.userAttributes().stream().filter(a -> "email".equals(a.name())).map(AttributeType::value).findFirst().orElse(null);
            boolean verified = u.userAttributes().stream().anyMatch(a -> "email_verified".equals(a.name()) && "true".equalsIgnoreCase(a.value()));
            if (!invited(u.userAttributes()).subject().equals(subject)) throw new ProviderFailure(Failure.IDENTITY_MISMATCH);
            return new Account(true, Boolean.TRUE.equals(u.enabled()), String.valueOf(u.userStatus()), email, verified);
        } catch (UserNotFoundException gone) {
            return new Account(false, false, null, null, false);
        } catch (ProviderFailure e) {
            throw e;
        } catch (RuntimeException e) {
            throw classify(e);
        }
    }

    @Override
    public void setEnabled(String subject, boolean enabled) throws ProviderFailure {
        try {
            if (enabled) client.adminEnableUser(AdminEnableUserRequest.builder().userPoolId(userPoolId).username(subject).build());
            else client.adminDisableUser(AdminDisableUserRequest.builder().userPoolId(userPoolId).username(subject).build());
        } catch (UserNotFoundException gone) {
            throw new ProviderFailure(Failure.PROVIDER_ACCOUNT_MISSING);
        } catch (RuntimeException e) {
            throw classify(e);
        }
    }

    @Override
    public void signOutEverywhere(String subject) throws ProviderFailure {
        try {
            client.adminUserGlobalSignOut(AdminUserGlobalSignOutRequest.builder().userPoolId(userPoolId).username(subject).build());
        } catch (UserNotFoundException gone) {
            throw new ProviderFailure(Failure.PROVIDER_ACCOUNT_MISSING);
        } catch (RuntimeException e) {
            throw classify(e);
        }
    }

    @Override
    public void resetPassword(String subject) throws ProviderFailure {
        try {
            client.adminResetUserPassword(AdminResetUserPasswordRequest.builder().userPoolId(userPoolId).username(subject).build());
        } catch (UserNotFoundException gone) {
            throw new ProviderFailure(Failure.PROVIDER_ACCOUNT_MISSING);
        } catch (UnsupportedUserStateException e) {
            throw new ProviderFailure(Failure.NOT_PENDING);
        } catch (RuntimeException e) {
            throw classify(e);
        }
    }

    @Override
    public void requestEmailChange(String subject, String newEmail) throws ProviderFailure {
        try {
            // Cognito itself accepts an email-change request for an address that already belongs to another account (the clash only
            // surfaces, or silently never does, at confirmation), so the pool is asked first. Anything found there is refused: another
            // subject's address, this account's own address, or an account whose identity cannot be read.
            try {
                client.adminGetUser(AdminGetUserRequest.builder().userPoolId(userPoolId).username(newEmail).build());
                throw new ProviderFailure(Failure.ADDRESS_IN_USE);
            } catch (UserNotFoundException free) {
                // no account holds the address: the request may go on
            }
            // email_verified is deliberately NOT sent: the pool's verify-before-update setting makes the provider hold the change until the
            // holder confirms the code it sends to the new address.
            client.adminUpdateUserAttributes(AdminUpdateUserAttributesRequest.builder().userPoolId(userPoolId).username(subject)
                    .userAttributes(List.of(attribute("email", newEmail))).build());
        } catch (ProviderFailure e) {
            throw e;
        } catch (AliasExistsException | UsernameExistsException taken) {
            throw new ProviderFailure(Failure.ADDRESS_IN_USE);
        } catch (UserNotFoundException gone) {
            throw new ProviderFailure(Failure.PROVIDER_ACCOUNT_MISSING);
        } catch (RuntimeException e) {
            throw classify(e);
        }
    }

    @Override
    public void confirmEmail(String accessToken, String code) throws ProviderFailure {
        try {
            client.verifyUserAttribute(VerifyUserAttributeRequest.builder().accessToken(accessToken).attributeName("email").code(code).build());
        } catch (CodeMismatchException | ExpiredCodeException bad) {
            throw new ProviderFailure(Failure.CODE_INVALID);
        } catch (RuntimeException e) {
            throw classify(e);
        }
    }

    /** The provider account behind this address or subject, which must still be waiting for its first sign-in. */
    private AdminGetUserResponse waitingUser(String subject) throws ProviderFailure {
        AdminGetUserResponse existing;
        try {
            existing = client.adminGetUser(AdminGetUserRequest.builder().userPoolId(userPoolId).username(subject).build());
        } catch (UserNotFoundException gone) {
            throw new ProviderFailure(Failure.PROVIDER_ACCOUNT_MISSING);
        }
        if (existing.userStatus() != UserStatusType.FORCE_CHANGE_PASSWORD) throw new ProviderFailure(Failure.NOT_PENDING);
        return existing;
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
