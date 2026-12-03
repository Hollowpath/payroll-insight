package com.portfolio.hrpayroll.hostedauth;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * The recorded attestation (design section 4) that the person holding the Admin sign-in and the person holding the Officer sign-in
 * are two different natural people. The software cannot verify that; it refuses to run without a complete record and writes the
 * record to the audit event. There is deliberately no field for an identity number or any personal identifier: the reference is a
 * checklist or ticket identifier, restricted to a small safe character set.
 */
public record Attestation(String operatorLabel, String evidenceCode, String reference, boolean confirmed) {
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9._:-]{1,64}");

    /** @param allowedEvidenceCodes the owner's fixed list (OQ-H-9, still open): supplied by configuration, never chosen here */
    void requireComplete(Set<String> allowedEvidenceCodes) {
        boolean ok = confirmed && operatorLabel != null && TOKEN.matcher(operatorLabel).matches()
                && reference != null && TOKEN.matcher(reference).matches()
                && evidenceCode != null && allowedEvidenceCodes.contains(evidenceCode);
        if (!ok) throw new ProvisioningRefused(ProvisioningRefused.Reason.ATTESTATION_INCOMPLETE);
    }
}
