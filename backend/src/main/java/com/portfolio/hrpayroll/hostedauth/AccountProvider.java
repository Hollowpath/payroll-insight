package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.hostedauth.EmployeeInvitationProvider.ProviderFailure;

/**
 * The identity provider's side of an existing person's account, addressed by the provider's stable subject and never by address: read its
 * state, enable or disable it, end its tokens, start a password reset, and change its login address with the provider's own verification
 * of the new address. A failure is one of a fixed set of codes ({@link EmployeeInvitationProvider.Failure}); provider text, tokens, codes
 * and addresses never leave the implementation. One attempt per call, no hidden retries: the caller decides and records.
 *
 * <p>The provider and the application's database cannot be updated atomically, so every caller treats the database as the authority and
 * reconciles the provider to it ({@link AccountLifecycleService}).
 */
public interface AccountProvider {
    /** What the provider says about one account. {@code email} is the address the provider currently signs in with. */
    record Account(boolean exists, boolean enabled, String status, String email, boolean emailVerified) {}

    Account describe(String subject) throws ProviderFailure;

    /** Enables or disables sign-in for the account (idempotent). */
    void setEnabled(String subject, boolean enabled) throws ProviderFailure;

    /** Invalidates the account's refresh and access tokens at the provider (idempotent). */
    void signOutEverywhere(String subject) throws ProviderFailure;

    /** Puts the account into reset-required, which sends the verified address a code (provider-side recovery). */
    void resetPassword(String subject) throws ProviderFailure;

    /**
     * Asks the provider to change the account's login address to {@code newEmail}. The pool requires verification before the update, so the
     * provider sends a code to the NEW address and keeps the old one in force until the account holder confirms it with
     * {@link #confirmEmail}. The application never marks the new address verified itself.
     *
     * <p>An implementation must not rely on the provider to reject an address that another account already holds (Cognito accepts such a
     * request): it looks the address up first and fails with {@link EmployeeInvitationProvider.Failure#ADDRESS_IN_USE}, without asking for
     * the change, if any account holds it.
     */
    void requestEmailChange(String subject, String newEmail) throws ProviderFailure;

    /** The signed-in account holder confirms the code from the new address, with their own access token (never an administrator's). */
    void confirmEmail(String accessToken, String code) throws ProviderFailure;
}
