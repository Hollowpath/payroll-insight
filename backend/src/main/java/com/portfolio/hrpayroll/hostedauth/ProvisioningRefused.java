package com.portfolio.hrpayroll.hostedauth;

/** The operator task refused to run. The reason is a fixed code: it never contains a subject, an email or any submitted value. */
public class ProvisioningRefused extends RuntimeException {
    public enum Reason {
        ATTESTATION_INCOMPLETE, ISSUER_MISMATCH, INVALID_INPUT, LOCAL_DATABASE, ADMIN_EXISTS, ADMIN_NOT_PROVISIONED,
        OFFICER_ACCOUNT_MISSING, OFFICER_EXISTS, SAME_SUBJECT, SUBJECT_IN_USE, ADMIN_EMAIL_MISMATCH, RECOVERY_TARGET_MISMATCH, EMAIL_IN_USE
    }

    private final Reason reason;

    public ProvisioningRefused(Reason reason) {
        super("Provisioning refused: " + reason);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
