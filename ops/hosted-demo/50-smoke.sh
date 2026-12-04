#!/usr/bin/env bash
# Automated part of the deployment smoke checklist (docs/hosted-demo-runbook.md, section 6). curl only: NO AWS call, no credential. Run it from a machine
# INSIDE ALLOWED_HTTPS_CIDR. It prints PASS / FAIL lines. The interactive sign-in, payslip and backup checks stay manual (the checklist).
# Usage: 50-smoke.sh <run id>      (or: DEMO_HOST=... ELASTIC_IP=... 50-smoke.sh)
set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$HERE/../.." && pwd)"; RUNS_DIR="${HOSTED_DEMO_RUNS_DIR:-$ROOT_DIR/.local/hosted-demo}"
RID="${1:-}"; [ -n "$RID" ] || RID="$(cat "$RUNS_DIR/LAST_RUN" 2>/dev/null)"
if [ -z "${DEMO_HOST:-}" ] && [ -f "$RUNS_DIR/$RID/state.env" ]; then set +u; . "$RUNS_DIR/$RID/state.env"; set -u; DEMO_HOST="${DEMO_HOST_NAME:-}"; ELASTIC_IP="${ELASTIC_IP:-}"; fi
: "${DEMO_HOST:?DEMO_HOST not known}"
FAILS=0; ok() { echo "PASS $*"; }; no() { echo "FAIL $*"; FAILS=$((FAILS+1)); }
T=(--max-time 20 --connect-timeout 8)
cd "${TMPDIR:-/tmp}" || exit 2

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
# 4. the sign-in redirect goes to Cognito with PKCE and the exact callback
hdr="$(curl -sS "${T[@]}" -o /dev/null -D - "https://$DEMO_HOST/api/auth/hosted/login" 2>/dev/null | tr -d '\r')"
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
