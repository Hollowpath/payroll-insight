package com.portfolio.hrpayroll.hostedauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.portfolio.hrpayroll.hostedauth.EmployeeInvitationProvider.Failure;
import com.portfolio.hrpayroll.hostedauth.EmployeeInvitationProvider.ProviderFailure;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.cognitoidentityprovider.CognitoIdentityProviderClient;
import software.amazon.awssdk.services.cognitoidentityprovider.model.AdminCreateUserRequest;
import software.amazon.awssdk.services.cognitoidentityprovider.model.AdminCreateUserResponse;
import software.amazon.awssdk.services.cognitoidentityprovider.model.AdminDeleteUserRequest;
import software.amazon.awssdk.services.cognitoidentityprovider.model.AdminGetUserRequest;
import software.amazon.awssdk.services.cognitoidentityprovider.model.AdminGetUserResponse;
import software.amazon.awssdk.services.cognitoidentityprovider.model.AttributeType;
import software.amazon.awssdk.services.cognitoidentityprovider.model.CodeDeliveryFailureException;
import software.amazon.awssdk.services.cognitoidentityprovider.model.CognitoIdentityProviderException;
import software.amazon.awssdk.services.cognitoidentityprovider.model.InvalidParameterException;
import software.amazon.awssdk.services.cognitoidentityprovider.model.MessageActionType;
import software.amazon.awssdk.services.cognitoidentityprovider.model.TooManyRequestsException;
import software.amazon.awssdk.services.cognitoidentityprovider.model.UnsupportedUserStateException;
import software.amazon.awssdk.services.cognitoidentityprovider.model.UserNotFoundException;
import software.amazon.awssdk.services.cognitoidentityprovider.model.UserStatusType;
import software.amazon.awssdk.services.cognitoidentityprovider.model.UserType;
import software.amazon.awssdk.services.cognitoidentityprovider.model.UsernameExistsException;

/**
 * The Cognito adapter against a stubbed SDK client: no AWS call, no credentials. The real delivery of the invitation message and the
 * recovery e-mail are the owner's live verification (docs/hosted-employee-invitations.md).
 */
class CognitoInvitationProviderTest {
    static final String POOL = "ap-southeast-1_Synthetic1";
    static final String EMAIL = "someone@example.invalid";

    CognitoIdentityProviderClient client;
    CognitoInvitationProvider provider;

    @BeforeEach
    void setUp() {
        client = mock(CognitoIdentityProviderClient.class);
        provider = new CognitoInvitationProvider(client, POOL);
    }

    static AdminCreateUserResponse createdWith(String sub) {
        return AdminCreateUserResponse.builder().user(UserType.builder().attributes(attr("sub", sub), attr("email", EMAIL)).build()).build();
    }

    static AttributeType attr(String name, String value) { return AttributeType.builder().name(name).value(value).build(); }

    static AdminGetUserResponse existing(UserStatusType status, String sub) {
        return AdminGetUserResponse.builder().userStatus(status)
                .userAttributes(List.of(attr("sub", sub), attr("email", EMAIL), attr("email_verified", "true"))).build();
    }

    static AdminGetUserResponse unverified(String sub, String verifiedValue) {
        List<AttributeType> a = verifiedValue == null ? List.of(attr("sub", sub), attr("email", EMAIL))
                : List.of(attr("sub", sub), attr("email", EMAIL), attr("email_verified", verifiedValue));
        return AdminGetUserResponse.builder().userStatus(UserStatusType.FORCE_CHANGE_PASSWORD).userAttributes(a).build();
    }

    static AdminGetUserResponse existingWithoutEmail(String sub) {
        return AdminGetUserResponse.builder().userStatus(UserStatusType.FORCE_CHANGE_PASSWORD).userAttributes(List.of(attr("sub", sub))).build();
    }

    @Test
    void aFirstInvitationCreatesTheAccountWithAVerifiedAddressAndReportsTheProvidersSubject() throws Exception {
        when(client.adminCreateUser(any(AdminCreateUserRequest.class))).thenReturn(createdWith("sub-1"));

        assertThat(provider.invite(EMAIL, "Synthetic Person").subject()).isEqualTo("sub-1");

        ArgumentCaptor<AdminCreateUserRequest> sent = ArgumentCaptor.forClass(AdminCreateUserRequest.class);
        verify(client).adminCreateUser(sent.capture());
        AdminCreateUserRequest r = sent.getValue();
        assertThat(r.userPoolId()).isEqualTo(POOL);
        assertThat(r.username()).isEqualTo(EMAIL);
        assertThat(r.messageAction()).as("a first send uses the pool's normal invitation").isNull();
        assertThat(r.userAttributes()).extracting(AttributeType::name, AttributeType::value)
                .contains(org.assertj.core.groups.Tuple.tuple("email", EMAIL), org.assertj.core.groups.Tuple.tuple("email_verified", "true"));
        verify(client, never()).adminGetUser(any(AdminGetUserRequest.class));
    }

    @Test
    void anExistingAccountForTheAddressIsNeverAdoptedWhateverItsState() {
        for (UserStatusType state : List.of(UserStatusType.FORCE_CHANGE_PASSWORD, UserStatusType.CONFIRMED)) {
            CognitoIdentityProviderClient c = mock(CognitoIdentityProviderClient.class);
            CognitoInvitationProvider p = new CognitoInvitationProvider(c, POOL);
            when(c.adminCreateUser(any(AdminCreateUserRequest.class))).thenThrow(UsernameExistsException.builder().message("synthetic").build());
            when(c.adminGetUser(any(AdminGetUserRequest.class))).thenReturn(existing(state, "sub-unrelated"));

            try {
                p.invite(EMAIL, "Synthetic Person");
                throw new AssertionError("expected a failure");
            } catch (ProviderFailure f) {
                assertThat(f.failure()).as(state.name()).isEqualTo(Failure.EXISTING_ACCOUNT);
            }
            verify(c, times(1)).adminCreateUser(any(AdminCreateUserRequest.class));       // the failed create only: nothing resent
            verify(c, never()).adminGetUser(any(AdminGetUserRequest.class));              // not even read
            verify(c, never()).adminDeleteUser(any(AdminDeleteUserRequest.class));
        }
    }

    @Test
    void aResendReadsTheAccountBySubjectThenResendsToTheAddressItHolds() throws Exception {
        when(client.adminGetUser(any(AdminGetUserRequest.class))).thenReturn(existing(UserStatusType.FORCE_CHANGE_PASSWORD, "sub-1"));
        when(client.adminCreateUser(any(AdminCreateUserRequest.class))).thenReturn(createdWith("sub-1"));

        assertThat(provider.resend("sub-1").subject()).isEqualTo("sub-1");

        ArgumentCaptor<AdminGetUserRequest> read = ArgumentCaptor.forClass(AdminGetUserRequest.class);
        verify(client, times(2)).adminGetUser(read.capture());
        assertThat(read.getAllValues()).extracting(AdminGetUserRequest::username).as("by subject, then the address is looked up").containsExactly("sub-1", EMAIL);
        ArgumentCaptor<AdminCreateUserRequest> sent = ArgumentCaptor.forClass(AdminCreateUserRequest.class);
        verify(client).adminCreateUser(sent.capture());
        assertThat(sent.getValue().username()).as("Cognito rejects the subject as a RESEND username").isEqualTo(EMAIL);
        assertThat(sent.getValue().messageAction()).isEqualTo(MessageActionType.RESEND);
        assertThat(sent.getValue().userAttributes()).as("no address is sent on a resend").isEmpty();
    }

    @Test
    void aResendRefusesAnAccountThatIsMissingInUseOrNotTheOneInvited() {
        when(client.adminGetUser(any(AdminGetUserRequest.class))).thenThrow(UserNotFoundException.builder().message("synthetic").build());
        assertThat(resendFailure("sub-1")).isEqualTo(Failure.PROVIDER_ACCOUNT_MISSING);

        when(client.adminGetUser(any(AdminGetUserRequest.class))).thenReturn(existing(UserStatusType.CONFIRMED, "sub-1"));
        assertThat(resendFailure("sub-1")).isEqualTo(Failure.NOT_PENDING);

        when(client.adminGetUser(any(AdminGetUserRequest.class))).thenReturn(existing(UserStatusType.FORCE_CHANGE_PASSWORD, "sub-other"));
        assertThat(resendFailure("sub-1")).isEqualTo(Failure.IDENTITY_MISMATCH);

        when(client.adminGetUser(any(AdminGetUserRequest.class))).thenReturn(existing(UserStatusType.FORCE_CHANGE_PASSWORD, "sub-1"));
        when(client.adminCreateUser(any(AdminCreateUserRequest.class))).thenThrow(UnsupportedUserStateException.builder().message("synthetic").build());
        assertThat(resendFailure("sub-1")).isEqualTo(Failure.NOT_PENDING);
        verify(client, never()).adminDeleteUser(any(AdminDeleteUserRequest.class));
    }

    @Test
    void aResendFailsClosedWhenTheSubjectReturnedIsNotTheOneAskedFor() {
        when(client.adminGetUser(any(AdminGetUserRequest.class))).thenReturn(existing(UserStatusType.FORCE_CHANGE_PASSWORD, "sub-1"));
        when(client.adminCreateUser(any(AdminCreateUserRequest.class))).thenReturn(createdWith("sub-other"));
        assertThat(resendFailure("sub-1")).isEqualTo(Failure.IDENTITY_MISMATCH);

        when(client.adminCreateUser(any(AdminCreateUserRequest.class)))
                .thenReturn(AdminCreateUserResponse.builder().user(UserType.builder().attributes(attr("email", EMAIL)).build()).build());
        assertThat(resendFailure("sub-1")).as("no subject returned").isEqualTo(Failure.NO_SUBJECT);

        when(client.adminCreateUser(any(AdminCreateUserRequest.class))).thenReturn(AdminCreateUserResponse.builder().build());
        assertThat(resendFailure("sub-1")).as("no user returned").isEqualTo(Failure.NO_SUBJECT);
        verify(client, never()).adminDeleteUser(any(AdminDeleteUserRequest.class));
    }

    @Test
    void aResendNeverSendsWhenThePendingAccountHasNoAddressOrIsNotTheSubjectAsked() {
        when(client.adminGetUser(any(AdminGetUserRequest.class))).thenReturn(existingWithoutEmail("sub-1"));
        assertThat(resendFailure("sub-1")).isEqualTo(Failure.REJECTED);

        when(client.adminGetUser(any(AdminGetUserRequest.class))).thenReturn(existing(UserStatusType.FORCE_CHANGE_PASSWORD, "sub-other"));
        assertThat(resendFailure("sub-1")).isEqualTo(Failure.IDENTITY_MISMATCH);
        verify(client, never()).adminCreateUser(any(AdminCreateUserRequest.class));
    }

    @Test
    void aResendNeverSendsToAnAddressThatIsNotVerified() {
        for (String v : new String[] {null, "false", ""}) {
            when(client.adminGetUser(any(AdminGetUserRequest.class))).thenReturn(unverified("sub-1", v));
            assertThat(resendFailure("sub-1")).as("email_verified=" + v).isEqualTo(Failure.REJECTED);
        }
        verify(client, times(3)).adminGetUser(any(AdminGetUserRequest.class));       // by subject only: the address is never even looked up
        verify(client, never()).adminCreateUser(any(AdminCreateUserRequest.class));
    }

    @Test
    void aResendNeverSendsUnlessTheAddressResolvesToTheSamePendingSubject() {
        AdminGetUserResponse bySubject = existing(UserStatusType.FORCE_CHANGE_PASSWORD, "sub-1");
        ArgumentCaptor<AdminGetUserRequest> lookups = ArgumentCaptor.forClass(AdminGetUserRequest.class);

        // the address belongs to a different account
        when(client.adminGetUser(any(AdminGetUserRequest.class))).thenReturn(bySubject, existing(UserStatusType.FORCE_CHANGE_PASSWORD, "sub-other"));
        assertThat(resendFailure("sub-1")).isEqualTo(Failure.IDENTITY_MISMATCH);
        verify(client, times(2)).adminGetUser(lookups.capture());
        assertThat(lookups.getAllValues()).extracting(AdminGetUserRequest::username).containsExactly("sub-1", EMAIL);

        // the address resolves to nothing
        when(client.adminGetUser(any(AdminGetUserRequest.class))).thenReturn(bySubject)
                .thenThrow(UserNotFoundException.builder().message("synthetic").build());
        assertThat(resendFailure("sub-1")).isEqualTo(Failure.IDENTITY_MISMATCH);

        // the address resolves to the same subject but it is no longer pending
        when(client.adminGetUser(any(AdminGetUserRequest.class))).thenReturn(bySubject, existing(UserStatusType.CONFIRMED, "sub-1"));
        assertThat(resendFailure("sub-1")).isEqualTo(Failure.NOT_PENDING);

        // the address lookup returns no usable subject
        when(client.adminGetUser(any(AdminGetUserRequest.class))).thenReturn(bySubject, existingWithoutEmail(null));
        assertThat(resendFailure("sub-1")).isEqualTo(Failure.NO_SUBJECT);

        verify(client, never()).adminCreateUser(any(AdminCreateUserRequest.class));
        verify(client, never()).adminDeleteUser(any(AdminDeleteUserRequest.class));
    }

    // ---- email change: Cognito itself accepts an update to an address another account holds, so the pool is asked first ----------

    private static final String NEW_EMAIL = "new.address@example.invalid";

    private Failure emailChangeFailure() {
        try {
            provider.requestEmailChange("sub-1", NEW_EMAIL);
            throw new AssertionError("expected a failure");
        } catch (ProviderFailure f) {
            return f.failure();
        }
    }

    @Test
    void anEmailChangeToAnAddressAnotherAccountHoldsIsRefusedBeforeCognitoIsAskedToChangeAnything() {
        // the stand-in accepts every update, duplicates included, as live Cognito does
        when(client.adminUpdateUserAttributes(any(software.amazon.awssdk.services.cognitoidentityprovider.model.AdminUpdateUserAttributesRequest.class)))
                .thenReturn(software.amazon.awssdk.services.cognitoidentityprovider.model.AdminUpdateUserAttributesResponse.builder().build());
        for (UserStatusType state : UserStatusType.knownValues()) {
            when(client.adminGetUser(any(AdminGetUserRequest.class))).thenReturn(existing(state, "sub-other"));
            assertThat(emailChangeFailure()).as(state.name()).isEqualTo(Failure.ADDRESS_IN_USE);
        }
        verify(client, never()).adminUpdateUserAttributes(any(software.amazon.awssdk.services.cognitoidentityprovider.model.AdminUpdateUserAttributesRequest.class));
    }

    @Test
    void anEmailChangeToTheAccountsOwnAddressOrAnUnreadableHolderIsAlsoRefused() {
        when(client.adminGetUser(any(AdminGetUserRequest.class))).thenReturn(existing(UserStatusType.CONFIRMED, "sub-1"));
        assertThat(emailChangeFailure()).as("held by the same subject").isEqualTo(Failure.ADDRESS_IN_USE);
        when(client.adminGetUser(any(AdminGetUserRequest.class))).thenReturn(existingWithoutEmail(null));
        assertThat(emailChangeFailure()).as("holder without a readable subject").isEqualTo(Failure.ADDRESS_IN_USE);
        verify(client, never()).adminUpdateUserAttributes(any(software.amazon.awssdk.services.cognitoidentityprovider.model.AdminUpdateUserAttributesRequest.class));
    }

    @Test
    void anEmailChangeToAFreeAddressIsLookedUpThenRequestedWithoutMarkingItVerified() throws Exception {
        when(client.adminGetUser(any(AdminGetUserRequest.class))).thenThrow(UserNotFoundException.builder().message("synthetic").build());
        provider.requestEmailChange("sub-1", NEW_EMAIL);

        ArgumentCaptor<AdminGetUserRequest> looked = ArgumentCaptor.forClass(AdminGetUserRequest.class);
        verify(client).adminGetUser(looked.capture());
        assertThat(looked.getValue().username()).isEqualTo(NEW_EMAIL);
        ArgumentCaptor<software.amazon.awssdk.services.cognitoidentityprovider.model.AdminUpdateUserAttributesRequest> sent = ArgumentCaptor.forClass(software.amazon.awssdk.services.cognitoidentityprovider.model.AdminUpdateUserAttributesRequest.class);
        verify(client).adminUpdateUserAttributes(sent.capture());
        assertThat(sent.getValue().username()).isEqualTo("sub-1");
        assertThat(sent.getValue().userAttributes()).extracting(AttributeType::name).containsExactly("email");
    }

    @Test
    void anEmailChangeIsNotRequestedWhenTheLookupItselfFails() {
        when(client.adminGetUser(any(AdminGetUserRequest.class))).thenThrow(TooManyRequestsException.builder().message("slow").build());
        assertThat(emailChangeFailure()).isEqualTo(Failure.UNAVAILABLE);
        verify(client, never()).adminUpdateUserAttributes(any(software.amazon.awssdk.services.cognitoidentityprovider.model.AdminUpdateUserAttributesRequest.class));
    }

    @Test
    void aProviderRefusalOfTheResendIsAFixedCode() {
        when(client.adminGetUser(any(AdminGetUserRequest.class))).thenReturn(existing(UserStatusType.FORCE_CHANGE_PASSWORD, "sub-1"));
        when(client.adminCreateUser(any(AdminCreateUserRequest.class))).thenThrow(InvalidParameterException.builder().message("synthetic " + EMAIL).build());
        assertThat(resendFailure("sub-1")).isEqualTo(Failure.REJECTED);
    }

    @Test
    void discardRemovesOnlyAnAccountStillWaitingForItsFirstSignIn() throws Exception {
        when(client.adminGetUser(any(AdminGetUserRequest.class))).thenReturn(existing(UserStatusType.FORCE_CHANGE_PASSWORD, "sub-1"));
        assertThat(provider.discard("sub-1")).isTrue();
        ArgumentCaptor<AdminDeleteUserRequest> deleted = ArgumentCaptor.forClass(AdminDeleteUserRequest.class);
        verify(client).adminDeleteUser(deleted.capture());
        assertThat(deleted.getValue().username()).isEqualTo("sub-1");

        CognitoIdentityProviderClient other = mock(CognitoIdentityProviderClient.class);
        CognitoInvitationProvider again = new CognitoInvitationProvider(other, POOL);
        when(other.adminGetUser(any(AdminGetUserRequest.class))).thenReturn(existing(UserStatusType.CONFIRMED, "sub-2"));
        assertThat(again.discard("sub-2")).as("an account someone already uses is left alone").isFalse();
        when(other.adminGetUser(any(AdminGetUserRequest.class))).thenThrow(UserNotFoundException.builder().message("synthetic").build());
        assertThat(again.discard("sub-3")).isFalse();
        verify(other, never()).adminDeleteUser(any(AdminDeleteUserRequest.class));
    }

    @Test
    void providerErrorsBecomeFixedCodesWithoutProviderText() {
        assertThat(failureWith(CodeDeliveryFailureException.builder().message("mailbox full for someone@example.invalid").build())).isEqualTo(Failure.DELIVERY_FAILED);
        assertThat(failureWith(InvalidParameterException.builder().message("bad").build())).isEqualTo(Failure.REJECTED);
        assertThat(failureWith(TooManyRequestsException.builder().message("slow down").build())).isEqualTo(Failure.UNAVAILABLE);
        assertThat(failureWith(SdkClientException.create("timeout"))).isEqualTo(Failure.UNAVAILABLE);
        assertThat(failureWith(CognitoIdentityProviderException.builder().statusCode(503).awsErrorDetails(AwsErrorDetails.builder().errorCode("ServiceUnavailable").build()).build()))
                .isEqualTo(Failure.UNAVAILABLE);
        assertThat(failureWith(CognitoIdentityProviderException.builder().statusCode(400)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("AccessDeniedException").build()).build())).isEqualTo(Failure.ACCESS_DENIED);
        for (Failure f : Failure.values()) {
            assertThat(f.message()).doesNotContain("@").doesNotContain("someone");
        }
    }

    @Test
    void aResponseWithoutAUsableSubjectIsRefused() {
        when(client.adminCreateUser(any(AdminCreateUserRequest.class))).thenReturn(AdminCreateUserResponse.builder().user(UserType.builder().attributes(attr("email", EMAIL)).build()).build());
        assertThat(failureOf()).isEqualTo(Failure.NO_SUBJECT);
    }

    private Failure failureWith(RuntimeException thrown) {
        when(client.adminCreateUser(any(AdminCreateUserRequest.class))).thenThrow(thrown);
        return failureOf();
    }

    private Failure resendFailure(String subject) {
        try {
            provider.resend(subject);
            throw new AssertionError("expected a failure");
        } catch (ProviderFailure f) {
            return f.failure();
        }
    }

    private Failure failureOf() {
        try {
            provider.invite(EMAIL, "Synthetic Person");
            throw new AssertionError("expected a failure");
        } catch (ProviderFailure f) {
            return f.failure();
        }
    }
}
