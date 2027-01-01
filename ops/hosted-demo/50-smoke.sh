#!/usr/bin/env bash
# Automated part of the deployment smoke checklist (docs/hosted-demo-runbook.md, section 6). curl only: NO AWS call, no credential. Run it from a machine
# INSIDE ALLOWED_HTTPS_CIDR. It prints PASS / FAIL lines. The interactive sign-in, payslip and backup checks stay manual (the checklist).
# Usage: 50-smoke.sh <run id>      (or: DEMO_HOST=... ELASTIC_IP=... 50-smoke.sh)
set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$HERE/../.." && pwd)"; RUNS_DIR="${HOSTED_DEMO_RUNS_DIR:-$ROOT_DIR/.local/hosted-demo}"
RID="${1:-}"; [ -n "$RID" ] || RID="$(cat "$RUNS_DIR/LAST_RUN" 2>/dev/null)"
if [ -f "$RUNS_DIR/$RID/state.env" ]; then _h="${DEMO_HOST:-}"; set +u; . "$RUNS_DIR/$RID/state.env"; set -u; DEMO_HOST="${_h:-${DEMO_HOST_NAME:-}}"; ELASTIC_IP="${ELASTIC_IP:-}"; METHOD="${CERT_METHOD_USED:-}"; fi   # the run's record decides the method; DEMO_HOST in the environment may still override the name
METHOD="${METHOD:-${CERT_METHOD:-}}"
: "${DEMO_HOST:?DEMO_HOST not known}"
FAILS=0; ok() { echo "PASS $*"; }; no() { echo "FAIL $*"; FAILS=$((FAILS+1)); }
T=(--max-time 20 --connect-timeout 8)
cd "${TMPDIR:-/tmp}" || exit 2
if [ "$METHOD" = local-ca ]; then
  # Domain-free option: the demo CA is not in this shell's curl bundle, so curl verifies against the PUBLIC demo CA certificate (the host name is still checked,
  # never -k). Normal system-store verification is proven by the Windows script below, which uses the Windows certificate store like the browser.
  : "${LOCAL_CA_CERT:?local-ca: export LOCAL_CA_CERT=<path of the PUBLIC demo CA certificate, ca.pem>}"; T+=(--cacert "$LOCAL_CA_CERT")
  # Git for Windows' curl is built on Schannel, which also asks for REVOCATION status; a leaf from the private demo CA has no CRL or OCSP address, so Schannel answers
  # "revocation status is unknown" (curl 60) although the chain and host name are fine (seen in the 2026-12-20 rehearsal). ONLY for a Schannel curl and ONLY here (the
  # local CA), tolerate an unavailable revocation lookup: --ssl-revoke-best-effort. The chain, the trust anchor (--cacert) and the host name are still verified; -k and
  # --ssl-no-revoke are never used, and the Windows-store check below stays independent. Public-CA runs never get the flag.
  if curl --version 2>/dev/null | head -1 | grep -qi schannel; then T+=(--ssl-revoke-best-effort); echo "INFO curl uses Schannel: revocation status is best-effort for the private demo CA (chain, trust and host name still verified)"; fi
  # 0. the name reaches the Elastic IP through the hosts file (curl asks the Windows resolver)
  rip="$(curl -sS "${T[@]}" -o /dev/null -w '%{remote_ip}' "https://$DEMO_HOST/" 2>/dev/null)"
  [ -z "${ELASTIC_IP:-}" ] || { [ "$rip" = "$ELASTIC_IP" ] && ok "$DEMO_HOST reaches the Elastic IP (hosts mapping in place)" || no "$DEMO_HOST connected to '${rip:-nothing}', expected $ELASTIC_IP (hosts line missing, stale, or outside the allowed CIDR)"; }
  if command -v "${SMOKE_POWERSHELL:-powershell.exe}" >/dev/null 2>&1 && [ -n "${ELASTIC_IP:-}" ]; then
    ps="$HERE/windows/smoke-system-trust.ps1"; command -v cygpath >/dev/null 2>&1 && ps="$(cygpath -w "$ps")"
    psout="$("${SMOKE_POWERSHELL:-powershell.exe}" -NoProfile -NonInteractive -ExecutionPolicy Bypass -File "$ps" -DemoHost "$DEMO_HOST" -ExpectedIp "$ELASTIC_IP" 2>&1 | tr -d '\r')"; printf '%s\n' "$psout" | grep -E '^(PASS|FAIL)'
    printf '%s\n' "$psout" | grep -q '^FAIL' && FAILS=$((FAILS+1))
    printf '%s\n' "$psout" | grep -q '^PASS .*Windows store' || { no "the Windows-store HTTPS check did not pass (normal certificate verification is required)"; }
  else no "local-ca: run windows/smoke-system-trust.ps1 on the viewing PC (powershell.exe or the Elastic IP is not available here); normal certificate verification is required"; fi
fi

# 1. HTTPS with the certificate and host name verified by the system trust store (no -k)
code="$(curl -sS "${T[@]}" -o /dev/null -w '%{http_code}' "https://$DEMO_HOST/" 2>/dev/null)"
[ "$code" = 200 ] && ok "https://$DEMO_HOST/ answers 200 with a verified certificate and host name" || no "https://$DEMO_HOST/ (status '${code:-none}'): outside the allowed CIDR, no DNS record yet, or a certificate problem"
# 2. the certificate names the host and outlives the demo
if command -v openssl >/dev/null 2>&1; then
  pem="$(echo | openssl s_client -connect "$DEMO_HOST:443" -servername "$DEMO_HOST" 2>/dev/null | openssl x509 2>/dev/null)"
  if [ -n "$pem" ]; then
    printf '%s' "$pem" | openssl x509 -noout -checkhost "$DEMO_HOST" 2>/dev/null | grep -q 'does match certificate' && ok "the served certificate names $DEMO_HOST" || no "the served certificate does not name $DEMO_HOST"
    printf '%s' "$pem" | openssl x509 -noout -checkend $((${DEADLINE_EPOCH:-0} > 0 ? DEADLINE_EPOCH - $(date -u +%s) : 86400)) >/dev/null 2>&1 && ok "the certificate is valid until at least the teardown deadline" || no "the certificate expires before the teardown deadline"
  else no "no certificate could be read from $DEMO_HOST:443"; fi
fi
# 3. plain HTTP is not served (nothing listens, or the rule is closed): a connection must fail
curl -sS "${T[@]}" -o /dev/null "http://$DEMO_HOST/" >/dev/null 2>&1 && no "port 80 answered" || ok "port 80 does not answer"
# 4. the sign-in redirect goes to Cognito with PKCE and the exact callback. Only a same-origin start (the app's own button) is accepted, so curl says it is one;
#    without that header (a cross-site link, a typed URL) nothing may happen: no cookie, no redirect to the provider.
#    The app also writes a random, non-secret marker cookie on the click and names it in the URL; a start without the pair is refused, so curl makes one.
#    It is sent with both requests, so the first differs from an accepted start only in the header.
attempt="$(openssl rand -base64 32 | tr '+/' '-_' | tr -d '=\r\n')"
hdr="$(curl -sS "${T[@]}" -H "Cookie: __Host-hrp_attempt=$attempt" -o /dev/null -D - "https://$DEMO_HOST/api/auth/hosted/login?attempt=$attempt" 2>/dev/null | tr -d '\r')"
if printf '%s\n' "$hdr" | grep -q '^HTTP/[0-9.]* 302' && ! printf '%s\n' "$hdr" | grep -qiE '^set-cookie:|^location:.*amazoncognito'; then ok "a sign-in start that is not same-origin sets no cookie and does not reach Cognito"; else no "a sign-in start without Sec-Fetch-Site: same-origin was not refused cleanly"; fi
hdr="$(curl -sS "${T[@]}" -H 'Sec-Fetch-Site: same-origin' -H "Cookie: __Host-hrp_attempt=$attempt" -o /dev/null -D - "https://$DEMO_HOST/api/auth/hosted/login?attempt=$attempt" 2>/dev/null | tr -d '\r')"
loc="$(printf '%s\n' "$hdr" | awk 'tolower($1)=="location:"{print $2}' | head -1)"
case "$loc" in
  https://*.auth.ap-southeast-1.amazoncognito.com/*) ok "sign-in redirects to the Cognito managed-login host";;
  *) no "sign-in did not redirect to the Cognito host (location '${loc:0:60}')";;
esac
case "$loc" in *code_challenge_method=S256*) ok "the authorize request carries PKCE (S256)";; *) no "no PKCE S256 in the authorize request";; esac
case "$loc" in *"redirect_uri=https%3A%2F%2F$DEMO_HOST%2Fapi%2Fauth%2Fhosted%2Fcallback"*) ok "the redirect_uri is exactly https://$DEMO_HOST/api/auth/hosted/callback";; *) no "the redirect_uri is not the expected callback";; esac
case "$loc" in *client_secret*|*code_verifier*) no "the authorize URL leaks a secret or verifier";; *) ok "no secret or verifier in the authorize URL";; esac
# 5. the API refuses an anonymous caller
code="$(curl -sS "${T[@]}" -o /dev/null -w '%{http_code}' "https://$DEMO_HOST/api/auth/me" 2>/dev/null)"; [ "$code" = 401 ] && ok "/api/auth/me answers 401 without a session" || no "/api/auth/me answered '$code', expected 401"
echo "--- manual from here: docs/hosted-demo-runbook.md section 6 (sign-in, Admin screen, payslip, logout, outside-CIDR timeout, backup pair)"
[ "$FAILS" -eq 0 ]
