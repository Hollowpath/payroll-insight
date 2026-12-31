package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.hostedauth.AccountProvider;
import com.portfolio.hrpayroll.hostedauth.EmployeeAccessService;
import com.portfolio.hrpayroll.hostedauth.EmployeeAccessService.AccessView;
import com.portfolio.hrpayroll.hostedauth.EmployeeAccessService.Status;
import com.portfolio.hrpayroll.hostedauth.EmployeeInvitationProvider;
import com.portfolio.hrpayroll.hostedauth.EmployeeInvitationStore;
import com.portfolio.hrpayroll.hostedauth.IdentityLinkStore;
import com.portfolio.hrpayroll.hostedauth.InvitationSettings;
import com.portfolio.hrpayroll.hostedauth.LoginTransactionStore;
import com.portfolio.hrpayroll.hostedauth.SessionStore;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.security.AppPrincipal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Hosted account lifecycle against PostgreSQL as the restricted runtime role, with a controllable fake in place of the provider's admin API:
 * Payroll Officer invitations, reversible suspension that is separate from permanent revocation, reinstatement, provider reconciliation after
 * partial failures and races, and the last-Administrator guard. What this cannot show, and the Cognito-only verification plan must: that
 * Cognito really honours disable, sign-out, reset and verify-before-update (docs/hosted-account-management.md).
 */
class AccountLifecycleIT extends IntegrationTestBase {
    static final String ISSUER = "https://idp.example.invalid/pool-1";
    static final HostedAuthPersistenceIT.TestClock CLOCK = new HostedAuthPersistenceIT.TestClock();
    static final FakeProvider PROVIDER = new FakeProvider();

    /** One provider account per subject: its enabled flag, scripted failures per operation, and a hook that runs after a call to model a race. */
    static final class FakeProvider implements EmployeeInvitationProvider, AccountProvider {
        record State(boolean enabled, String email) {}
        final Map<String, State> bySubject = new ConcurrentHashMap<>();
        final List<String> log = new CopyOnWriteArrayList<>();
        final ConcurrentLinkedDeque<Failure> failNext = new ConcurrentLinkedDeque<>();
        volatile Runnable afterCall = () -> {};

        void reset() {
            bySubject.clear();
            log.clear();
            failNext.clear();
            afterCall = () -> {};
        }

        private void gate(String what) throws ProviderFailure {
            log.add(what);
            Failure f = failNext.poll();
            if (f != null) throw new ProviderFailure(f);
        }

        @Override public Invited invite(String email, String displayName) throws ProviderFailure {
            gate("invite");
            String sub = UUID.randomUUID().toString();
            bySubject.put(sub, new State(true, email));
            return new Invited(sub);
        }
        @Override public Invited resend(String subject) throws ProviderFailure { gate("resend"); return new Invited(subject); }
        @Override public boolean discard(String subject) { log.add("discard"); return bySubject.remove(subject) != null; }
        @Override public Account describe(String subject) throws ProviderFailure {
            gate("describe");
            State s = bySubject.get(subject);
            return s == null ? new Account(false, false, null, null, false) : new Account(true, s.enabled(), "CONFIRMED", s.email(), true);
        }
        @Override public void setEnabled(String subject, boolean enabled) throws ProviderFailure {
            gate(enabled ? "enable" : "disable");
            bySubject.computeIfPresent(subject, (k, v) -> new State(enabled, v.email()));
            afterCall.run();
        }
        @Override public void signOutEverywhere(String subject) throws ProviderFailure { gate("signout"); }
        @Override public void resetPassword(String subject) throws ProviderFailure { gate("reset"); }
        @Override public void requestEmailChange(String subject, String newEmail) throws ProviderFailure { gate("email-request"); }
        @Override public void confirmEmail(String accessToken, String code) throws ProviderFailure { gate("email-confirm"); }

        boolean enabled(String subject) { return bySubject.get(subject).enabled(); }
        long count(String what) { return log.stream().filter(what::equals).count(); }
    }

    @Autowired PlatformTransactionManager txManager;
    @Autowired AuditService auditService;

    OperationalClock operational;
    IdentityLinkStore links;
    SessionStore sessions;
    LoginTransactionStore transactions;
    EmployeeInvitationStore invitations;
    EmployeeAccessService access;
    AppPrincipal admin;
    Accounts acc;

    @BeforeEach
    void setUp() {
        CLOCK.set(HostedAuthPersistenceIT.T0);
        PROVIDER.reset();
        OWNER_JDBC.execute("TRUNCATE auth_session, auth_login_transaction, identity_link, employee_access_invitation, employee_invitation_cancellation, "
                + "account_suspension, account_provider_sync, account_email_change CASCADE");
        operational = new OperationalClock(CLOCK);
        links = new IdentityLinkStore(jdbc, operational);
        sessions = new SessionStore(jdbc, operational);
        transactions = new LoginTransactionStore(jdbc, operational);
        invitations = new EmployeeInvitationStore(jdbc, operational);
        access = new EmployeeAccessService(jdbc, new TransactionTemplate(txManager), auditService, links, operational, ISSUER,
                new InvitationSettings(true, "synthetic_pool", "synthetic-region-1", Duration.ofDays(7), Duration.ofSeconds(5)), PROVIDER, PROVIDER);
        acc = seedAccounts();
        admin = new AppPrincipal(accountOf("admin@example.invalid"), Role.ADMIN, null);
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    UUID accountOf(String email) { return OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE email = ?", UUID.class, email); }

    /** Invites and then simulates the first sign-in: the person is ACTIVE with a live session. Returns the provider subject. */
    String activate(UUID employeeId) {
        AccessView sent = access.invite(admin, employeeId);
        assertThat(sent.status()).isEqualTo(Status.PENDING);
        UUID account = OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE employee_id = ?", UUID.class, employeeId);
        UUID link = OWNER_JDBC.queryForObject("SELECT id FROM identity_link WHERE user_identity_id = ? AND status = 'ACTIVE'", UUID.class, account);
        invitations.markAccepted(link);
        return OWNER_JDBC.queryForObject("SELECT subject FROM identity_link WHERE id = ?", String.class, link);
    }

    static final String BINDER = "test-binder";

    String signIn(UUID employeeId) {
        UUID link = OWNER_JDBC.queryForObject("SELECT l.id FROM identity_link l JOIN user_identity u ON u.id = l.user_identity_id WHERE u.employee_id = ? AND l.status = 'ACTIVE'", UUID.class, employeeId);
        LoginTransactionStore.Started s = transactions.start("/home", BINDER, HostedTestSupport.ATTEMPT);
        UUID tx = transactions.consume(s.rawState(), s.rawBinder()).orElseThrow().id();
        return sessions.issue(tx, link, BINDER, HostedTestSupport.ATTEMPT).orElseThrow();
    }

    boolean sessionLive(String cookie) { return sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, cookie, ISSUER).isPresent(); }
    long audits(String type) { return OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event WHERE action = ?", Long.class, type); }
    String sync(UUID employeeId) {
        List<String> r = OWNER_JDBC.queryForList("SELECT s.state FROM account_provider_sync s JOIN user_identity u ON u.id = s.user_identity_id WHERE u.employee_id = ?", String.class, employeeId);
        return r.isEmpty() ? null : r.get(0);
    }

    // ---- Payroll Officer invitations ----------------------------------------------------------------------------------

    @Test
    void thePayrollOfficerIsInvitedThroughTheSameScreenAsAnEmployeeAndTheAdministratorIsNotInvitable() {
        String subject = activate(acc.officerId());
        assertThat(access.view(admin, acc.officerId()).status()).isEqualTo(Status.ACTIVE);
        assertThat(links.findActive(ISSUER, subject)).isPresent();
        assertThat(PROVIDER.count("invite")).isEqualTo(1);
        // An Employee and the Officer are independent: the Employee is still not invited.
        assertThat(access.view(admin, acc.employeeAId()).status()).isEqualTo(Status.NOT_INVITED);
    }

    @Test
    void aRevokedOfficerCanNeverBeInvitedOrReinstatedAgainThroughTheApplication() {
        activate(acc.officerId());
        access.revoke(admin, acc.officerId(), "Left the company");
        assertThatThrownBy(() -> access.invite(admin, acc.officerId())).isInstanceOf(ConflictException.class).hasMessageContaining("final");
        assertThatThrownBy(() -> access.reinstate(admin, acc.officerId(), "x")).isInstanceOf(ConflictException.class);
        assertThat(access.view(admin, acc.officerId()).status()).isEqualTo(Status.REVOKED);
    }

    // ---- suspension and reinstatement ---------------------------------------------------------------------------------

    @Test
    void suspendingEndsEverySessionAtOnceBlocksSignInDisablesTheProviderAndLeavesTheLinkAndHistoryAlone() {
        String subject = activate(acc.employeeAId());
        String cookie = signIn(acc.employeeAId());
        String second = signIn(acc.employeeAId());
        assertThat(sessionLive(cookie)).isTrue();

        AccessView view = access.suspend(admin, acc.employeeAId(), "Under investigation");
        assertThat(view.status()).isEqualTo(Status.SUSPENDED);
        assertThat(view.canReinstate()).isTrue();
        assertThat(view.canSuspend()).isFalse();
        assertThat(sessionLive(cookie)).isFalse();
        assertThat(sessionLive(second)).isFalse();
        assertThat(links.findActive(ISSUER, subject)).isEmpty();                              // the callback would answer "not authorized"
        assertThat(PROVIDER.enabled(subject)).isFalse();
        assertThat(PROVIDER.count("signout")).isEqualTo(1);
        assertThat(sync(acc.employeeAId())).isEqualTo("IN_SYNC");
        // Not a revocation: the identity link is still ACTIVE and the V23 guard has nothing to say.
        assertThat(OWNER_JDBC.queryForObject("SELECT status FROM identity_link WHERE subject = ?", String.class, subject)).isEqualTo("ACTIVE");
        assertThat(links.hasFinalRevocation(accountOf(acc.employeeAEmail()))).isFalse();
        assertThat(audits("EMPLOYEE_ACCESS_SUSPENDED")).isEqualTo(1);
        assertThatThrownBy(() -> access.suspend(admin, acc.employeeAId(), "again")).isInstanceOf(ConflictException.class);
    }

    @Test
    void reinstatingRestoresSignInButNotTheOldSessionsAndEnablesTheProviderFirst() {
        String subject = activate(acc.employeeAId());
        String cookie = signIn(acc.employeeAId());
        access.suspend(admin, acc.employeeAId(), "Under investigation");

        AccessView view = access.reinstate(admin, acc.employeeAId(), "Cleared");
        assertThat(view.status()).isEqualTo(Status.ACTIVE);
        assertThat(PROVIDER.enabled(subject)).isTrue();
        assertThat(links.findActive(ISSUER, subject)).isPresent();
        assertThat(sessionLive(cookie)).isFalse();                                            // a suspended session never comes back
        assertThat(signIn(acc.employeeAId())).isNotBlank();                                   // a new sign-in works
        assertThat(sync(acc.employeeAId())).isEqualTo("IN_SYNC");
        assertThat(audits("EMPLOYEE_ACCESS_REINSTATED")).isEqualTo(1);
        // Suspend and reinstate can repeat; each needs a reason.
        assertThat(access.suspend(admin, acc.employeeAId(), "Second time").status()).isEqualTo(Status.SUSPENDED);
        assertThatThrownBy(() -> access.reinstate(admin, acc.employeeAId(), "  ")).isInstanceOf(com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException.class);
    }

    @Test
    void ifTheProviderCannotBeEnabledTheReinstatementDoesNotHappenAndThePersonStaysBlocked() {
        String subject = activate(acc.employeeAId());
        access.suspend(admin, acc.employeeAId(), "Under investigation");
        PROVIDER.failNext.add(EmployeeInvitationProvider.Failure.UNAVAILABLE);

        assertThatThrownBy(() -> access.reinstate(admin, acc.employeeAId(), "Cleared")).isInstanceOf(EmployeeAccessService.ProviderStepFailed.class);
        assertThat(access.view(admin, acc.employeeAId()).status()).isEqualTo(Status.SUSPENDED);
        assertThat(links.findActive(ISSUER, subject)).isEmpty();
        assertThat(audits("EMPLOYEE_ACCESS_PROVIDER_STEP_FAILED")).isEqualTo(1);
        // Retrying works.
        assertThat(access.reinstate(admin, acc.employeeAId(), "Cleared").status()).isEqualTo(Status.ACTIVE);
    }

    @Test
    void ifTheProviderCannotBeDisabledTheSuspensionStillHoldAndReconcileFixesTheProviderLater() {
        String subject = activate(acc.employeeAId());
        String cookie = signIn(acc.employeeAId());
        PROVIDER.failNext.add(EmployeeInvitationProvider.Failure.UNAVAILABLE);                // the first provider call (describe) fails

        AccessView view = access.suspend(admin, acc.employeeAId(), "Under investigation");
        assertThat(view.status()).isEqualTo(Status.SUSPENDED);
        assertThat(sessionLive(cookie)).isFalse();                                            // the database already blocks the person
        assertThat(links.findActive(ISSUER, subject)).isEmpty();
        assertThat(view.providerSync()).isEqualTo("FAILED");
        assertThat(PROVIDER.enabled(subject)).isTrue();                                       // the provider is behind, not the application

        AccessView fixed = access.reconcile(admin, acc.employeeAId());
        assertThat(fixed.providerSync()).isEqualTo("IN_SYNC");
        assertThat(PROVIDER.enabled(subject)).isFalse();
    }

    @Test
    void aSuspendAndAReinstateRacingEachOtherConvergeOnTheDatabasesFinalAnswer() {
        String subject = activate(acc.employeeAId());
        // While the suspend is talking to the provider (right after it disabled the account), another Admin reinstates.
        PROVIDER.afterCall = () -> {
            PROVIDER.afterCall = () -> {};
            access.reinstate(admin, acc.employeeAId(), "Mistake");
        };
        access.suspend(admin, acc.employeeAId(), "Under investigation");

        assertThat(access.view(admin, acc.employeeAId()).status()).isEqualTo(Status.ACTIVE);  // the database's last word
        assertThat(PROVIDER.enabled(subject)).isTrue();                                       // and the provider agrees
        assertThat(sync(acc.employeeAId())).isEqualTo("IN_SYNC");
        assertThat(links.findActive(ISSUER, subject)).isPresent();
    }

    @Test
    void permanentRevocationStaysFinalEvenAfterASuspensionAndDisablesTheProviderAccount() {
        String subject = activate(acc.employeeAId());
        access.suspend(admin, acc.employeeAId(), "Under investigation");
        AccessView revoked = access.revoke(admin, acc.employeeAId(), "Left the company");
        assertThat(revoked.status()).isEqualTo(Status.REVOKED);
        assertThat(PROVIDER.enabled(subject)).isFalse();
        assertThatThrownBy(() -> access.reinstate(admin, acc.employeeAId(), "Oops")).isInstanceOf(ConflictException.class).hasMessageContaining("final");
        assertThatThrownBy(() -> access.invite(admin, acc.employeeAId())).isInstanceOf(ConflictException.class);
        assertThatThrownBy(() -> links.create(accountOf(acc.employeeAEmail()), ISSUER, UUID.randomUUID().toString(), null)).hasMessageContaining("final");
    }

    @Test
    void suspendingNeedsAPersonWhoHasSignedInAndNeverTouchesPayrollHistory() {
        access.invite(admin, acc.employeeBId());                                              // pending, never signed in
        assertThatThrownBy(() -> access.suspend(admin, acc.employeeBId(), "x")).isInstanceOf(ConflictException.class);
        long before = OWNER_JDBC.queryForObject("SELECT count(*) FROM employee", Long.class);
        activate(acc.employeeAId());
        access.suspend(admin, acc.employeeAId(), "Under investigation");
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM employee", Long.class)).isEqualTo(before);
        assertThat(OWNER_JDBC.queryForObject("SELECT active FROM user_identity WHERE email = ?", Boolean.class, acc.employeeAEmail())).isTrue();
    }

    @Test
    void aPasswordResetIsOnlyForAnActivePersonAndStartsTheProvidersOwnRecovery() {
        activate(acc.employeeAId());
        access.resetPassword(admin, acc.employeeAId());
        assertThat(PROVIDER.count("reset")).isEqualTo(1);
        assertThat(audits("EMPLOYEE_ACCESS_PASSWORD_RESET_STARTED")).isEqualTo(1);
        access.suspend(admin, acc.employeeAId(), "Under investigation");
        assertThatThrownBy(() -> access.resetPassword(admin, acc.employeeAId())).isInstanceOf(ConflictException.class);
    }

    @Test
    void onlyTheAdministratorMaySuspendAndTheRefusalIsAudited() {
        activate(acc.employeeAId());
        AppPrincipal officer = new AppPrincipal(accountOf(acc.officerEmail()), Role.PAYROLL_OFFICER, acc.officerId());
        assertThatThrownBy(() -> access.suspend(officer, acc.employeeAId(), "x")).isInstanceOf(EmployeeAccessService.Refused.class);
        assertThat(audits("EMPLOYEE_ACCESS_REFUSED")).isEqualTo(1);
        assertThat(access.view(admin, acc.employeeAId()).status()).isEqualTo(Status.ACTIVE);
    }

    // ---- the last Administrator ---------------------------------------------------------------------------------------

    @Test
    void theAdministratorCanNeverBeSuspendedNotEvenByADirectInsert() {
        UUID adminAccount = admin.userId();
        assertThatThrownBy(() -> jdbc.update("INSERT INTO account_suspension (id, user_identity_id, suspended_at, suspended_by, reason) VALUES (?, ?, now(), ?, 'x')",
                UUID.randomUUID(), adminAccount, adminAccount)).hasMessageContaining("Administrator cannot be suspended");
    }

    @Test
    void theAdministratorsOnlyActiveLinkCannotBeEndedButCanBeReplacedInOneTransaction() {
        UUID adminAccount = admin.userId();
        String first = UUID.randomUUID().toString();
        UUID firstLink = links.create(adminAccount, ISSUER, first, null);
        TransactionTemplate tx = new TransactionTemplate(txManager);

        // Ending it alone leaves the Administrator locked out: refused when the transaction commits.
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> links.revoke(firstLink, adminAccount, "oops"))).hasMessageContaining("active sign-in link");
        assertThat(OWNER_JDBC.queryForObject("SELECT status FROM identity_link WHERE id = ?", String.class, firstLink)).isEqualTo("ACTIVE");

        // A recovery that replaces the link in the same transaction is allowed.
        String second = UUID.randomUUID().toString();
        tx.executeWithoutResult(s -> {
            links.revoke(firstLink, adminAccount, "Lost the sign-in; owner-assisted recovery");
            links.create(adminAccount, ISSUER, second, null);
        });
        assertThat(links.findActive(ISSUER, second)).isPresent();
        assertThat(links.findActive(ISSUER, first)).isEmpty();
    }
}
