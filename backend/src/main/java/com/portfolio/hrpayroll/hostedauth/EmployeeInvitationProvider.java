package com.portfolio.hrpayroll.hostedauth;

/**
 * The identity provider's side of an Employee invitation. The provider's own subject is the stable identity of an invitation: the first
 * send creates the account from the address and reports its subject; every later resend and any cleanup addresses that account by
 * subject, never by address, so an edited address on the employee record can neither reach nor create another provider account. A
 * failure is one of a fixed set of codes; provider text, tokens and addresses never leave the implementation.
 */
public interface EmployeeInvitationProvider {
    record Invited(String subject) {}

    enum Failure {
        /** The provider could not be reached or throttled the call. Nothing is known to have been sent; try again. */
        UNAVAILABLE("The sign-in provider could not be reached. Try again shortly."),
        /** The provider accepted the account but could not deliver the message. */
        DELIVERY_FAILED("The invitation email could not be delivered. Check the address and try again."),
        /** The provider refused the request (invalid address or settings). */
        REJECTED("The sign-in provider refused the invitation."),
        /** The provider account exists but is not waiting for its first sign-in. */
        NOT_PENDING("The sign-in provider account is not waiting for an invitation. The owner must resolve it."),
        /** An account for this address already exists at the provider and this application did not create it for this person. */
        EXISTING_ACCOUNT("An account for this address already exists at the sign-in provider, and this application cannot tell whether it belongs to this invitation. Nothing was sent or linked, and that account was not touched. The owner must check it at the provider. Remove it only if it is confirmed to be an orphan created by this invitation. If it is legitimate or ownership is unclear, keep it and resolve the address conflict before trying again."),
        /** The provider account that was invited no longer exists. */
        PROVIDER_ACCOUNT_MISSING("The invited account no longer exists at the sign-in provider. Cancel the invitation and send a new one."),
        /** The application is not permitted to invite. */
        ACCESS_DENIED("The application is not permitted to send invitations. Contact the owner."),
        /** The provider returned no usable subject. */
        NO_SUBJECT("The sign-in provider returned no identity for this invitation."),
        /** Set by the service, not the provider: the identity differs from the one already bound to this person. */
        IDENTITY_MISMATCH("The provider's identity for this invitation differs from the one already linked. The owner must resolve it."),
        /** Set by the service: the provider's identity is already linked to someone else. */
        SUBJECT_IN_USE("That sign-in identity is already linked to another account."),
        /** Set by the service: access was revoked while this send was in flight; nothing was linked. */
        ACCESS_REVOKED("Access was revoked while the invitation was being sent. Nothing was linked."),
        /** Set by the service: the login email was edited while this send was in flight; the person it reached was not linked. */
        RECIPIENT_CHANGED("The login email was changed while the invitation was being sent. Nothing was linked; send the invitation again."),
        /** The new login address is already used by another account at the provider. */
        ADDRESS_IN_USE("That address is already in use at the sign-in provider."),
        /** The verification code was wrong, expired or already used. */
        CODE_INVALID("The verification code is wrong or has expired."),
        /** The provider did not confirm the change that the application expected. */
        NOT_CONFIRMED("The sign-in provider has not confirmed the change yet."),
        /** No provider connection is configured for account changes in this environment. */
        NOT_CONFIGURED("The sign-in provider is not configured for account changes here. The application still blocks the account.");

        private final String message;
        Failure(String message) { this.message = message; }
        public String message() { return message; }
    }

    class ProviderFailure extends Exception {
        private final Failure failure;
        public ProviderFailure(Failure failure) {
            super(failure.name());
            this.failure = failure;
        }
        public Failure failure() { return failure; }
    }

    /**
     * The first invitation for this person: creates the provider account for the address and sends the invitation. If an account for the
     * address already exists it is NEVER taken over, whatever its state: a matching address and a waiting-for-first-sign-in status do not
     * prove that the account was made by this application for this person (a timed-out earlier send looks exactly like an unrelated
     * pending account). It fails with {@link Failure#EXISTING_ACCOUNT} and an owner reconciles it at the provider.
     */
    Invited invite(String email, String displayName) throws ProviderFailure;

    /**
     * Re-sends the invitation to the account with this subject (restarting its expiry). Never creates an account.
     *
     * <p>The subject is the only input. An implementation may have to address the send by the account's own sign-in address (Cognito
     * rejects the subject as the username of a resend), and then it must, before sending anything: read the account by subject and require
     * it to be pending with that subject; require the address it holds to be provider-verified (else {@link Failure#REJECTED});
     * look that address up at the provider and require it to resolve to the same pending subject (else {@link Failure#IDENTITY_MISMATCH}
     * or {@link Failure#NOT_PENDING}); and afterwards require the provider's response to carry the requested subject (else
     * {@link Failure#IDENTITY_MISMATCH} or {@link Failure#NO_SUBJECT}). The address is never taken from the application's records.
     * If any precondition fails, nothing is sent.
     */
    Invited resend(String subject) throws ProviderFailure;

    /**
     * Removes the account with this subject if, and only if, it is still waiting for its first sign-in. Returns whether it was removed;
     * a different state or an unknown subject is left alone.
     */
    boolean discard(String subject) throws ProviderFailure;
}
