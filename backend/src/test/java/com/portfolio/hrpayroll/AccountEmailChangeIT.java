package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.hostedauth.AccountEmailChangeService;
import com.portfolio.hrpayroll.hostedauth.AccountEmailChangeService.State;
import com.portfolio.hrpayroll.hostedauth.AccountProvider;
import com.portfolio.hrpayroll.hostedauth.EmployeeInvitationProvider.Failure;
import com.portfolio.hrpayroll.hostedauth.EmployeeInvitationProvider.ProviderFailure;
import com.portfolio.hrpayroll.hostedauth.IdentityLinkStore;
import com.portfolio.hrpayroll.hostedauth.StepUpTokens;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.security.AppPrincipal;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Login-email change against PostgreSQL as the restricted runtime role, with a fake provider that models verify-before-update: the new
 * address is only pending until the holder confirms the code with their own token, and the old address stays in force until then.
 * What it cannot show (the real Cognito behaviour) is listed in docs/hosted-account-management.md.
 */
class AccountEmailChangeIT extends IntegrationTestBase {
    static final String ISSUER = "https://idp.example.invalid/pool-1";
    static final String CODE = "123456";
    static final HostedAuthPersistenceIT.TestClock CLOCK = new HostedAuthPersistenceIT.TestClock();

    static final class EmailProvider implements AccountProvider {
        record Acct(String email, String pending) {}
        final Map<String, Acct> bySubject = new ConcurrentHashMap<>();
        final ConcurrentLinkedDeque<Failure> failNext = new ConcurrentLinkedDeque<>();
        volatile boolean applyThenTimeOut;
        /** Runs inside confirmEmail, before the provider answers: models a cancel, an expiry or a retry racing the call. */
        volatile Runnable duringConfirm = () -> {};

        private void gate() throws ProviderFailure {
            Failure f = failNext.poll();
            if (f != null) throw new ProviderFailure(f);
        }
        @Override public Account describe(String subject) throws ProviderFailure {
            Acct a = bySubject.get(subject);
            return a == null ? new Account(false, false, null, null, false) : new Account(true, true, "CONFIRMED", a.email(), true);
        }
        String describeEmail(String subject) { return bySubject.get(subject).email(); }
        @Override public void setEnabled(String subject, boolean enabled) {}
        @Override public void signOutEverywhere(String subject) {}
        @Override public void resetPassword(String subject) {}
        @Override public void requestEmailChange(String subject, String newEmail) throws ProviderFailure {
            gate();
            boolean taken = bySubject.values().stream().anyMatch(a -> a.email().equalsIgnoreCase(newEmail));
            if (taken) throw new ProviderFailure(Failure.ADDRESS_IN_USE);
            bySubject.computeIfPresent(subject, (k, v) -> new Acct(v.email(), newEmail));
        }
        @Override public void confirmEmail(String accessToken, String code) throws ProviderFailure {
            gate();
            duringConfirm.run();
            if (!CODE.equals(code)) throw new ProviderFailure(Failure.CODE_INVALID);
            bySubject.replaceAll((k, v) -> v.pending() != null && accessToken.equals("token-" + k) ? new Acct(v.pending(), null) : v);
            if (applyThenTimeOut) { applyThenTimeOut = false; throw new ProviderFailure(Failure.UNAVAILABLE); }
        }
    }

    static final EmailProvider PROVIDER = new EmailProvider();

    @Autowired PlatformTransactionManager txManager;
    @Autowired AuditService auditService;
    @Autowired com.portfolio.hrpayroll.employee.EmployeeService employeeService;

    StepUpTokens stepUp;
    final java.util.List<String> revoked = new java.util.concurrent.CopyOnWriteArrayList<>();
    AccountEmailChangeService service;
    Accounts acc;
    AppPrincipal admin;
    AppPrincipal officer;
    AppPrincipal employeeA;
    String officerSub, aSub;
    UUID sessionA = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        CLOCK.set(HostedAuthPersistenceIT.T0);
        PROVIDER.bySubject.clear();
        PROVIDER.failNext.clear();
        PROVIDER.duringConfirm = () -> {};
        PROVIDER.applyThenTimeOut = false;
        OWNER_JDBC.execute("TRUNCATE auth_session, auth_login_transaction, identity_link, employee_access_invitation, employee_invitation_cancellation, "
                + "account_suspension, account_provider_sync, account_email_change CASCADE");
        OperationalClock operational = new OperationalClock(CLOCK);
        revoked.clear();
        stepUp = new StepUpTokens(CLOCK, token -> revoked.add(token));
        service = new AccountEmailChangeService(jdbc, new TransactionTemplate(txManager), auditService, operational, ISSUER, PROVIDER, stepUp);
        acc = seedAccounts();
        IdentityLinkStore links = new IdentityLinkStore(jdbc, operational);
        admin = new AppPrincipal(accountOf("admin@example.invalid"), Role.ADMIN, null);
        officer = new AppPrincipal(accountOf("officer@example.invalid"), Role.PAYROLL_OFFICER, acc.officerId());
        employeeA = new AppPrincipal(accountOf("a@example.invalid"), Role.EMPLOYEE, acc.employeeAId());
        officerSub = link(links, officer.userId(), "officer@example.invalid");
        aSub = link(links, employeeA.userId(), "a@example.invalid");
        link(links, admin.userId(), "admin@example.invalid");
    }

    UUID accountOf(String email) { return OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE email = ?", UUID.class, email); }
    String emailOf(UUID account) { return OWNER_JDBC.queryForObject("SELECT email FROM user_identity WHERE id = ?", String.class, account); }
    long audits(String type) { return OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event WHERE action = ?", Long.class, type); }

    String link(IdentityLinkStore links, UUID account, String email) {
        String sub = "sub-" + UUID.randomUUID();
        links.create(account, ISSUER, sub, account);
        PROVIDER.bySubject.put(sub, new EmailProvider.Acct(email, null));
        return sub;
    }

    @Test
    void theHolderChangesTheirOwnEmailOnlyAfterTheNewAddressIsVerifiedAndTheLinkIsUntouched() {
        UUID linkBefore = OWNER_JDBC.queryForObject("SELECT id FROM identity_link WHERE user_identity_id = ? AND status = 'ACTIVE'", UUID.class, employeeA.userId());
        var started = service.startOwn(employeeA, "New.Address@Example.invalid");
        assertThat(started.state()).isEqualTo(State.AWAITING_CODE);
        assertThat(started.maskedNewEmail()).isEqualTo("n***@e***");
        assertThat(emailOf(employeeA.userId())).as("the old address stays in force until the new one is verified").isEqualTo("a@example.invalid");
        assertThat(PROVIDER.describeEmail(aSub)).isEqualTo("a@example.invalid");

        assertThat(service.viewOwn(employeeA, sessionA).canConfirm()).as("no step-up token yet").isFalse();
        assertThatThrownBy(() -> service.confirm(employeeA, sessionA, CODE)).isInstanceOf(AccountEmailChangeService.StepFailed.class);

        stepUp.hold(sessionA, employeeA.userId(), "token-" + aSub, "refresh-a");
        assertThatThrownBy(() -> service.confirm(employeeA, sessionA, "000000")).isInstanceOf(AccountEmailChangeService.StepFailed.class);
        assertThat(emailOf(employeeA.userId())).isEqualTo("a@example.invalid");
        var done = service.confirm(employeeA, sessionA, CODE);
        assertThat(done.state()).isEqualTo(State.COMMITTED);
        assertThat(emailOf(employeeA.userId())).isEqualTo("new.address@example.invalid");
        assertThat(OWNER_JDBC.queryForObject("SELECT id FROM identity_link WHERE user_identity_id = ? AND status = 'ACTIVE'", UUID.class, employeeA.userId())).isEqualTo(linkBefore);
        assertThat(stepUp.ready(sessionA)).as("the token is dropped after use").isFalse();
        assertThat(audits("ACCOUNT_EMAIL_CHANGE_COMMITTED")).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForList("SELECT summary::text FROM audit_event WHERE action LIKE 'ACCOUNT_EMAIL_CHANGE%'", String.class))
                .noneMatch(s -> s.contains("example.invalid"));
    }

    @Test
    void anAdminCanStartAChangeForAnEmployeeButCannotCompleteItAndTheCodeGoesToTheNewMailbox() {
        var started = service.startFor(admin, acc.employeeAId(), "moved@example.invalid");
        assertThat(started.startedByAdmin()).isTrue();
        assertThat(started.canConfirm()).isFalse();
        // The Admin has no way to confirm for someone else: confirm() works only on the caller's own account and needs that person's own token.
        stepUp.hold(sessionA, employeeA.userId(), "token-" + aSub, "refresh-a");
        assertThat(service.reconcile(admin, null, acc.employeeAId()).state()).as("the provider has not applied it").isEqualTo(State.AWAITING_CODE);
        assertThat(emailOf(employeeA.userId())).isEqualTo("a@example.invalid");
        assertThat(service.confirm(employeeA, sessionA, CODE).state()).isEqualTo(State.COMMITTED);
        assertThat(emailOf(employeeA.userId())).isEqualTo("moved@example.invalid");
    }

    @Test
    void anOfficerOrEmployeeCannotStartAChangeForSomeoneElseAndTheAdministratorIsNotChangedByAnAdminRoute() {
        assertThatThrownBy(() -> service.startFor(officer, acc.employeeAId(), "x@example.invalid")).isInstanceOf(ConflictException.class);
        assertThatThrownBy(() -> service.startFor(employeeA, acc.officerId(), "x@example.invalid")).isInstanceOf(ConflictException.class);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM account_email_change", Long.class)).isZero();
    }

    @Test
    void theSoleAdministratorChangesTheirOwnEmailWithoutLosingTheirLink() {
        UUID adminLink = OWNER_JDBC.queryForObject("SELECT id FROM identity_link WHERE user_identity_id = ? AND status = 'ACTIVE'", UUID.class, admin.userId());
        String adminSub = OWNER_JDBC.queryForObject("SELECT subject FROM identity_link WHERE id = ?", String.class, adminLink);
        UUID session = UUID.randomUUID();
        service.startOwn(admin, "owner@example.invalid");
        stepUp.hold(session, admin.userId(), "token-" + adminSub, "refresh-admin");
        assertThat(service.confirm(admin, session, CODE).state()).isEqualTo(State.COMMITTED);
        assertThat(emailOf(admin.userId())).isEqualTo("owner@example.invalid");
        assertThat(OWNER_JDBC.queryForObject("SELECT status FROM identity_link WHERE id = ?", String.class, adminLink)).isEqualTo("ACTIVE");
    }

    @Test
    void duplicateAddressesAreRefusedGenericallyBothInTheDatabaseAndAtTheProvider() {
        assertThatThrownBy(() -> service.startOwn(employeeA, "officer@example.invalid")).isInstanceOf(ConflictException.class).hasMessage("That address cannot be used for this account.");
        assertThatThrownBy(() -> service.startOwn(employeeA, "OFFICER@example.invalid")).isInstanceOf(ConflictException.class);
        // An address another open change already claims.
        service.startOwn(employeeA, "wanted@example.invalid");
        assertThatThrownBy(() -> service.startOwn(officer, "wanted@example.invalid")).isInstanceOf(ConflictException.class).hasMessage("That address cannot be used for this account.");
        // One open change per account.
        assertThatThrownBy(() -> service.startOwn(employeeA, "other@example.invalid")).isInstanceOf(ConflictException.class).hasMessageContaining("already in progress");
        // The provider's own duplicate refusal ends that change cleanly.
        PROVIDER.bySubject.put("sub-ghost", new EmailProvider.Acct("ghost@example.invalid", null));
        assertThatThrownBy(() -> service.startOwn(officer, "ghost@example.invalid")).isInstanceOf(ConflictException.class);
        assertThat(service.viewOwn(officer, UUID.randomUUID()).state()).isEqualTo(State.FAILED);
        assertThat(emailOf(officer.userId())).isEqualTo("officer@example.invalid");
    }

    @Test
    void aTimeoutAfterTheProviderAppliedTheChangeIsHealedByReadingTheProviderAndNeverGuessed() {
        service.startOwn(employeeA, "healed@example.invalid");
        UUID session = UUID.randomUUID();
        stepUp.hold(session, employeeA.userId(), "token-" + aSub, "refresh-a");
        PROVIDER.applyThenTimeOut = true;
        assertThatThrownBy(() -> service.confirm(employeeA, session, CODE)).isInstanceOf(AccountEmailChangeService.StepFailed.class);
        assertThat(emailOf(employeeA.userId())).as("the database did not guess").isEqualTo("a@example.invalid");
        assertThat(service.reconcile(employeeA, session, null).state()).isEqualTo(State.COMMITTED);
        assertThat(emailOf(employeeA.userId())).isEqualTo("healed@example.invalid");
        // Safe to repeat.
        assertThat(service.reconcile(employeeA, session, null).state()).isEqualTo(State.COMMITTED);
        assertThat(audits("ACCOUNT_EMAIL_CHANGE_COMMITTED")).isEqualTo(1);
    }

    @Test
    void anUnknownOutcomeOnRequestStaysOpenAndARetryOfTheSameAddressIsIdempotent() {
        PROVIDER.failNext.add(Failure.UNAVAILABLE);
        assertThatThrownBy(() -> service.startOwn(employeeA, "retry@example.invalid")).isInstanceOf(AccountEmailChangeService.StepFailed.class);
        assertThat(service.viewOwn(employeeA, null).state()).isEqualTo(State.REQUESTING);
        assertThat(service.startOwn(employeeA, "retry@example.invalid").state()).isEqualTo(State.AWAITING_CODE);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM account_email_change WHERE user_identity_id = ?", Long.class, employeeA.userId())).isEqualTo(1);
    }

    @Test
    void aChangeCanBeCancelledAndAnExpiredOneIsClosedAfterwards() {
        service.startOwn(employeeA, "cancelled@example.invalid");
        assertThat(service.cancelOwn(employeeA, sessionA).state()).isEqualTo(State.CANCELLED);
        assertThat(service.viewOwn(employeeA, sessionA).canCancel()).isFalse();
        CLOCK.set(HostedAuthPersistenceIT.T0.plus(Duration.ofMinutes(1)));                    // a later start, so "latest" is unambiguous
        service.startOwn(employeeA, "slow@example.invalid");
        CLOCK.set(HostedAuthPersistenceIT.T0.plus(AccountEmailChangeService.VALIDITY).plus(Duration.ofMinutes(5)));
        assertThat(service.viewOwn(employeeA, sessionA).state()).isEqualTo(State.EXPIRED);
        assertThat(emailOf(employeeA.userId())).isEqualTo("a@example.invalid");
    }

    @Test
    void aStrayProviderChangeWithNoOpenRequestIsReportedAsDivergedAndNeverAdopted() {
        PROVIDER.bySubject.put(aSub, new EmailProvider.Acct("stray@example.invalid", null));
        assertThat(service.viewOwn(employeeA, sessionA).diverged()).isTrue();
        assertThat(service.reconcile(employeeA, sessionA, null).state()).isEqualTo(State.NONE);
        assertThat(emailOf(employeeA.userId())).isEqualTo("a@example.invalid");
    }

    @Test
    void aSuspendedPersonCannotStartAChange() {
        OWNER_JDBC.update("INSERT INTO account_suspension (id, user_identity_id, reason, suspended_by, suspended_at) VALUES (?, ?, 'test', ?, now())", UUID.randomUUID(), employeeA.userId(), admin.userId());
        assertThatThrownBy(() -> service.startOwn(employeeA, "later@example.invalid")).isInstanceOf(ConflictException.class);
    }

    @Test
    void theEmployeeEditFormCannotSilentlyChangeTheLoginEmailOfAPersonWhoSignsInThroughTheProvider() {
        var row = OWNER_JDBC.queryForMap("SELECT full_name, identity_number, date_of_birth, phone, join_date, tax_residency, marital_status, dependants, version FROM employee WHERE id = ?", acc.employeeAId());
        java.util.function.Function<String, com.portfolio.hrpayroll.employee.EmployeeRequests.UpdateEmployeeRequest> req = email ->
                new com.portfolio.hrpayroll.employee.EmployeeRequests.UpdateEmployeeRequest((String) row.get("full_name"), (String) row.get("identity_number"),
                        ((java.sql.Date) row.get("date_of_birth")).toLocalDate(), email, (String) row.get("phone"), ((java.sql.Date) row.get("join_date")).toLocalDate(), null,
                        com.portfolio.hrpayroll.employee.Declarations.TaxResidency.valueOf((String) row.get("tax_residency")), com.portfolio.hrpayroll.employee.Declarations.MaritalStatus.valueOf((String) row.get("marital_status")),
                        com.portfolio.hrpayroll.employee.Declarations.Dependants.valueOf((String) row.get("dependants")), ((Number) row.get("version")).longValue(), null);
        assertThatThrownBy(() -> employeeService.update(acc.employeeAId(), req.apply("silent@example.invalid"), com.portfolio.hrpayroll.audit.Actor.user(admin.userId(), "ADMIN")))
                .isInstanceOf(com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException.class);
        assertThat(emailOf(employeeA.userId())).isEqualTo("a@example.invalid");
    }

    // ---- confirmation against concurrent cancellation, expiry and retries; uncertain outcomes -----------------------------

    @Test
    void aCancellationRacingTheConfirmationIsRefusedAndTheConfirmationCommits() {
        service.startOwn(employeeA, "raced@example.invalid");
        stepUp.hold(sessionA, employeeA.userId(), "token-" + aSub, "refresh-a");
        java.util.concurrent.atomic.AtomicReference<Throwable> raced = new java.util.concurrent.atomic.AtomicReference<>();
        PROVIDER.duringConfirm = () -> {
            try { service.cancelOwn(employeeA, sessionA); } catch (Throwable t) { raced.set(t); }
            try { service.cancelFor(admin, acc.employeeAId()); } catch (Throwable t) { raced.set(t); }
        };
        assertThat(service.confirm(employeeA, sessionA, CODE).state()).isEqualTo(State.COMMITTED);
        assertThat(raced.get()).isInstanceOf(ConflictException.class).hasMessageContaining("in progress");
        assertThat(emailOf(employeeA.userId())).isEqualTo("raced@example.invalid");
        assertThat(PROVIDER.describeEmail(aSub)).isEqualTo("raced@example.invalid");
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM account_email_change WHERE state = 'CANCELLED'", Long.class)).isZero();
    }

    @Test
    void anExpiryReachedDuringTheConfirmationDoesNotExpireItUnderTheHolder() {
        service.startOwn(employeeA, "late@example.invalid");
        stepUp.hold(sessionA, employeeA.userId(), "token-" + aSub, "refresh-a");
        PROVIDER.duringConfirm = () -> {
            CLOCK.set(HostedAuthPersistenceIT.T0.plus(AccountEmailChangeService.VALIDITY).plus(Duration.ofSeconds(1)));
            service.viewOwn(employeeA, sessionA);              // anything that would normally sweep an expired change
        };
        assertThat(service.confirm(employeeA, sessionA, CODE).state()).isEqualTo(State.COMMITTED);
        assertThat(emailOf(employeeA.userId())).isEqualTo("late@example.invalid");
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM account_email_change WHERE state = 'EXPIRED'", Long.class)).isZero();
    }

    @Test
    void aSecondConfirmationWhileOneIsInFlightIsRefusedWithoutTouchingTheProviderTwice() {
        service.startOwn(employeeA, "twice@example.invalid");
        stepUp.hold(sessionA, employeeA.userId(), "token-" + aSub, "refresh-a");
        java.util.concurrent.atomic.AtomicReference<Throwable> second = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        PROVIDER.duringConfirm = () -> {
            if (calls.incrementAndGet() == 1) {
                try { service.confirm(employeeA, sessionA, CODE); } catch (Throwable t) { second.set(t); }
            }
        };
        assertThat(service.confirm(employeeA, sessionA, CODE).state()).isEqualTo(State.COMMITTED);
        assertThat(second.get()).isInstanceOf(ConflictException.class).hasMessageContaining("already in progress");
        assertThat(calls.get()).isEqualTo(1);
        assertThat(audits("ACCOUNT_EMAIL_CHANGE_COMMITTED")).isEqualTo(1);
    }

    @Test
    void aWrongCodeReleasesTheChangeForARetryAndKeepsTheTokensWhileTheyLast() {
        service.startOwn(employeeA, "retry2@example.invalid");
        stepUp.hold(sessionA, employeeA.userId(), "token-" + aSub, "refresh-a");
        assertThatThrownBy(() -> service.confirm(employeeA, sessionA, "000000")).isInstanceOf(AccountEmailChangeService.StepFailed.class);
        assertThat(service.viewOwn(employeeA, sessionA).state()).isEqualTo(State.AWAITING_CODE);
        assertThat(revoked).as("a wrong code does not end the tokens").isEmpty();
        assertThat(service.confirm(employeeA, sessionA, CODE).state()).isEqualTo(State.COMMITTED);
        assertThat(revoked).containsExactly("refresh-a");           // revoked once, after the confirmation
    }

    @Test
    void anUncertainConfirmationStaysInFlightCannotBeCancelledAndIsSettledByReconciliation() {
        service.startOwn(employeeA, "unsure@example.invalid");
        stepUp.hold(sessionA, employeeA.userId(), "token-" + aSub, "refresh-a");
        PROVIDER.failNext.add(Failure.UNAVAILABLE);                // the provider call fails with an unknown outcome
        assertThatThrownBy(() -> service.confirm(employeeA, sessionA, CODE)).isInstanceOf(AccountEmailChangeService.StepFailed.class);
        assertThat(service.viewOwn(employeeA, sessionA).state()).isEqualTo(State.CONFIRMING);
        assertThatThrownBy(() -> service.cancelOwn(employeeA, sessionA)).isInstanceOf(ConflictException.class);
        assertThatThrownBy(() -> service.confirm(employeeA, sessionA, CODE)).as("the lease still holds").isInstanceOf(ConflictException.class);
        assertThat(emailOf(employeeA.userId())).isEqualTo("a@example.invalid");
        assertThat(revoked).as("an uncertain outcome keeps the token so the holder can retry").isEmpty();

        // The provider did NOT apply it; once the lease lapses, reconciliation puts it back to waiting for the code.
        CLOCK.set(HostedAuthPersistenceIT.T0.plus(AccountEmailChangeService.CONFIRM_LEASE).plus(Duration.ofSeconds(1)));
        assertThat(service.reconcile(employeeA, sessionA, null).state()).isEqualTo(State.AWAITING_CODE);
        assertThat(service.confirm(employeeA, sessionA, CODE).state()).isEqualTo(State.COMMITTED);
    }

    @Test
    void anUncertainConfirmationThatTheProviderAppliedIsCommittedByReconciliationEvenWithinTheLease() {
        service.startOwn(employeeA, "applied@example.invalid");
        stepUp.hold(sessionA, employeeA.userId(), "token-" + aSub, "refresh-a");
        PROVIDER.applyThenTimeOut = true;
        assertThatThrownBy(() -> service.confirm(employeeA, sessionA, CODE)).isInstanceOf(AccountEmailChangeService.StepFailed.class);
        assertThat(service.viewOwn(employeeA, sessionA).state()).isEqualTo(State.CONFIRMING);
        assertThat(service.reconcile(admin, null, acc.employeeAId()).state()).isEqualTo(State.COMMITTED);
        assertThat(emailOf(employeeA.userId())).isEqualTo("applied@example.invalid");
    }

    @Test
    void cancellingOrExpiringAChangeEndsTheHoldersTokens() {
        service.startOwn(employeeA, "cancel-tokens@example.invalid");
        stepUp.hold(sessionA, employeeA.userId(), "token-" + aSub, "refresh-a");
        service.cancelFor(admin, acc.employeeAId());
        assertThat(revoked).containsExactly("refresh-a");
        assertThat(stepUp.ready(sessionA)).isFalse();
    }

    // ---- fencing: a stale operation never overwrites a newer confirmation --------------------------------------------------

    @Test
    void aStaleReleaseFromASupersededAttemptCannotOverwriteTheNewerConfirmation() {
        service.startOwn(employeeA, "fenced@example.invalid");
        stepUp.hold(sessionA, employeeA.userId(), "token-" + aSub, "refresh-a");
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<Throwable> second = new java.util.concurrent.atomic.AtomicReference<>();
        PROVIDER.duringConfirm = () -> {
            if (calls.incrementAndGet() != 1) return;
            // While attempt X waits on the provider its lease lapses and a retry (attempt Y) takes over and succeeds.
            CLOCK.set(HostedAuthPersistenceIT.T0.plus(AccountEmailChangeService.CONFIRM_LEASE).plus(Duration.ofSeconds(5)));
            try { service.confirm(employeeA, sessionA, CODE); } catch (Throwable t) { second.set(t); }
        };
        // Attempt X then learns its (wrong) code was refused and would normally release the row back to AWAITING_CODE.
        assertThatThrownBy(() -> service.confirm(employeeA, sessionA, "000000")).isInstanceOf(AccountEmailChangeService.StepFailed.class);
        assertThat(second.get()).isNull();
        assertThat(service.viewOwn(employeeA, sessionA).state()).as("the stale release did not undo the newer commit").isEqualTo(State.COMMITTED);
        assertThat(emailOf(employeeA.userId())).isEqualTo("fenced@example.invalid");
        assertThat(OWNER_JDBC.queryForObject("SELECT state FROM account_email_change", String.class)).isEqualTo("COMMITTED");
    }

    @Test
    void anExpiryThatReadAnUnclaimedRowCannotExpireItOnceAConfirmationClaimedIt() {
        service.startOwn(employeeA, "claimed@example.invalid");
        stepUp.hold(sessionA, employeeA.userId(), "token-" + aSub, "refresh-a");
        CLOCK.set(HostedAuthPersistenceIT.T0.plus(AccountEmailChangeService.VALIDITY).plus(Duration.ofSeconds(1)));
        UUID attempt = UUID.randomUUID();
        service.betweenReadAndWriteForTest(() -> OWNER_JDBC.update("UPDATE account_email_change SET state = 'CONFIRMING', confirm_started_at = now(), confirm_attempt = ?", attempt));

        service.viewOwn(employeeA, sessionA);                    // reads the row as expired AWAITING_CODE; a claim lands before the expiry write

        assertThat(OWNER_JDBC.queryForObject("SELECT state FROM account_email_change", String.class)).isEqualTo("CONFIRMING");
        assertThat(OWNER_JDBC.queryForObject("SELECT confirm_attempt FROM account_email_change", UUID.class)).isEqualTo(attempt);
        assertThat(audits("ACCOUNT_EMAIL_CHANGE_EXPIRED")).isZero();
        assertThat(revoked).as("nothing expired, so the holder's tokens stay").isEmpty();
    }

    @Test
    void aReconcileThatSawALapsedLeaseCannotRevertANewerClaim() {
        service.startOwn(employeeA, "newer@example.invalid");
        UUID attemptX = UUID.randomUUID();
        UUID attemptY = UUID.randomUUID();
        java.time.OffsetDateTime t0 = java.time.OffsetDateTime.ofInstant(HostedAuthPersistenceIT.T0, java.time.ZoneOffset.UTC);
        OWNER_JDBC.update("UPDATE account_email_change SET state = 'CONFIRMING', confirm_started_at = ?, confirm_attempt = ?", t0.minusMinutes(5), attemptX);   // lapsed at the service's clock (T0)
        service.betweenReadAndWriteForTest(() -> OWNER_JDBC.update("UPDATE account_email_change SET confirm_started_at = ?, confirm_attempt = ?", t0, attemptY));      // a newer claim, fresh lease

        service.reconcile(employeeA, sessionA, null);            // the provider has not applied it

        assertThat(OWNER_JDBC.queryForObject("SELECT state FROM account_email_change", String.class)).as("the newer claim is untouched").isEqualTo("CONFIRMING");
        assertThat(OWNER_JDBC.queryForObject("SELECT confirm_attempt FROM account_email_change", UUID.class)).isEqualTo(attemptY);
    }
}
