// Explicit trust of the ONE throwaway certificate each smoke harness generates, instead of switching certificate validation off.
// TEST-ONLY. Used by every harness in this directory (docs/hosted-smoke-test.md).
//
//  - Node requests (health checks, the copied-cookie probes): `trustOnly` makes the request trust exactly that certificate as its CA
//    and ask for the app's host name (`servername`), so Node still checks the certificate against that name. A different certificate
//    or a different name fails.
//  - Chrome: `chromeTrustArg` is Chrome's `--ignore-certificate-errors-spki-list=<sha256 of the certificate's public key>`. It exempts
//    only certificates carrying that key. Every other certificate is validated normally, which matters when the browser also talks to a
//    REAL provider (the Cognito spike): `ignoreHTTPSErrors: true` / `--ignore-certificate-errors` would have accepted any certificate
//    for any site. Chrome applies the exemption to the whole chain with that key, so it also does not check the host name for it; the
//    host name is still checked on the Node side and by the certificate's own subjectAltName in the harness's checks.
import { readFileSync } from 'node:fs';
import { createHash, X509Certificate } from 'node:crypto';

/** https.request options trusting only `certPath` and verifying `hostName` (the name the app is served under). */
export function trustOnly(certPath, hostName) {
  // rejectUnauthorized is set explicitly, so a caller's NODE_TLS_REJECT_UNAUTHORIZED=0 cannot switch verification off for these requests.
  // checkServerIdentity is left at Node's default, which checks the certificate against `servername`.
  return { ca: readFileSync(certPath), servername: hostName, rejectUnauthorized: true };
}

/** base64 SHA-256 of the certificate's SubjectPublicKeyInfo: the pin Chrome's flag expects. */
export function spkiPin(certPath) {
  const cert = new X509Certificate(readFileSync(certPath));
  return createHash('sha256').update(cert.publicKey.export({ type: 'spki', format: 'der' })).digest('base64');
}

/** The Chrome argument that trusts exactly the certificate at `certPath` and nothing else. */
export function chromeTrustArg(certPath) {
  return `--ignore-certificate-errors-spki-list=${spkiPin(certPath)}`;
}
