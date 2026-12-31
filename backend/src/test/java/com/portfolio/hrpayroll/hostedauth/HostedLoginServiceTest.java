package com.portfolio.hrpayroll.hostedauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The authorization URL and the fail-closed callback, with the stores mocked (no database). */
class HostedLoginServiceTest {
    final LoginTransactionStore transactions = mock(LoginTransactionStore.class);
    final HostedSessions sessions = mock(HostedSessions.class);
    final IdentityLinkStore links = mock(IdentityLinkStore.class);
    final ProviderTokenClient provider = mock(ProviderTokenClient.class);
    final IdTokenValidator validator = mock(IdTokenValidator.class);
    final HostedLoginService service = new HostedLoginService(IdTokenValidatorTest.SETTINGS, transactions, sessions, links, provider, validator);

    static LoginTransactionStore.Started transaction() {
        return new LoginTransactionStore.Started(UUID.randomUUID(), "state", "binder", "n-1");
    }

    @Test
    void anOrdinarySignInForcesAFreshAuthenticationAndAsksOnlyForOpenid() {
        when(transactions.start(any())).thenReturn(transaction());
        String url = service.start("/home").authorizationUrl().toString();
        assertThat(url).contains("&prompt=login").contains("scope=openid&").doesNotContain("aws.cognito.signin.user.admin");
        assertThat(url.split("prompt=")).hasSize(2);
    }

    @Test
    void aStepUpForcesAFreshAuthenticationAndKeepsItsExtraScope() {
        when(transactions.startStepUp(any(), any(), any())).thenReturn(transaction());
        String url = service.startStepUp(UUID.randomUUID(), UUID.randomUUID()).authorizationUrl().toString();
        assertThat(url).contains("&prompt=login").contains("scope=openid%20aws.cognito.signin.user.admin&");
        assertThat(url.split("prompt=")).hasSize(2);
    }

    @Test
    void onlyAConsumedOrdinarySignInThatFailedReportsWhenItStarted() throws Exception {
        Instant startedAt = Instant.parse("2026-12-01T10:00:00Z");
        assertThat(service.callback(List.of("code"), List.of("state"), false, List.of("binder")))
                .as("nothing consumed: a replay or a bad state").isEqualTo(new HostedLoginService.Failed());
        assertThat(service.callback(List.of(), List.of(), false, List.of("binder"))).isEqualTo(new HostedLoginService.Failed());

        LoginTransactionStore.Consumed ordinary = new LoginTransactionStore.Consumed(UUID.randomUUID(), "n-1", "/home", null, null, startedAt);
        when(transactions.consume("state", "binder")).thenReturn(Optional.of(ordinary));
        assertThat(service.callback(List.of(), List.of("state"), true, List.of("binder"))).isEqualTo(new HostedLoginService.Failed(startedAt));
        when(provider.exchange(any(), any())).thenThrow(new IllegalStateException("unexpected"));
        assertThat(service.callback(List.of("code"), List.of("state"), false, List.of("binder"))).isEqualTo(new HostedLoginService.Failed(startedAt));

        LoginTransactionStore.Consumed stepUp = new LoginTransactionStore.Consumed(UUID.randomUUID(), "n-1", "/home", UUID.randomUUID(), UUID.randomUUID(), startedAt);
        when(transactions.consume("state", "binder")).thenReturn(Optional.of(stepUp));
        assertThat(service.callback(List.of(), List.of("state"), true, List.of("binder"))).isEqualTo(new HostedLoginService.Failed());
    }

    @Test
    void aTransactionWithoutAStartTimeFailsClosedAtTheCallback() throws Exception {
        // A token that is valid in every respect, including a fresh auth_time: only the missing start time can refuse it.
        IdTokenValidatorTest.keys();
        IdTokenValidator real = IdTokenValidatorTest.validator;
        HostedLoginService strict = new HostedLoginService(IdTokenValidatorTest.SETTINGS, transactions, sessions, links, provider, real);
        when(transactions.consume("state", "binder")).thenReturn(Optional.of(new LoginTransactionStore.Consumed(UUID.randomUUID(), "n-1", "/home")));
        when(provider.exchange(any(), any())).thenReturn(new ProviderTokenClient.ProviderTokens(IdTokenValidatorTest.token(IdTokenValidatorTest.NOW.getEpochSecond()), null, null));
        assertThat(strict.callback(List.of("code"), List.of("state"), false, List.of("binder"))).isInstanceOf(HostedLoginService.Failed.class);
        verifyNoInteractions(sessions, links);
    }

    @Test
    void theCallbackValidatesAgainstTheTransactionsStartForAnOrdinarySignInToo() throws Exception {
        Instant startedAt = Instant.parse("2026-12-01T10:00:00Z");
        when(transactions.consume("state", "binder")).thenReturn(Optional.of(
                new LoginTransactionStore.Consumed(UUID.randomUUID(), "n-1", "/home", null, null, startedAt)));
        when(provider.exchange(any(), any())).thenReturn(new ProviderTokenClient.ProviderTokens("id-token", null, null));
        when(validator.validate("id-token", "n-1", startedAt)).thenThrow(new IdTokenValidator.InvalidIdTokenException());
        assertThat(service.callback(List.of("code"), List.of("state"), false, List.of("binder"))).isInstanceOf(HostedLoginService.Failed.class);
        org.mockito.Mockito.verify(validator).validate("id-token", "n-1", startedAt);
        verifyNoInteractions(sessions, links);
    }
}
