#!/usr/bin/env bash
# OFFLINE proof of the domain-free option (CERT_METHOD=local-ca): a hosts-file name on the owner's PC, a name-constrained demo CA whose key stays on the PC,
# ingress for one /32, one HTTPS origin everywhere, and the smoke test's normal-verification requirement. No AWS call is made (stand-in CLI), nothing is changed
# on this PC (the Windows commands are only printed). Run from Git Bash:  bash ops/hosted-demo/tests/test-local-ca.sh
set -u
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"; OPS="$HERE/.."; ROOT="$(cd "$OPS/../.." && pwd)"
FAILS=0; PASSES=0; SKIPS=0
# ISOLATION: the scripts under test read run state from state.env, but also from the CALLER'S environment (20-cognito.sh refuses a run whose COGNITO_POOL_ID is already
# set, and dies on a stray ADMIN_EMAIL outside invitations mode). A shell that had sourced a real or verification run's cognito.env therefore failed the 20-cognito
# check alone. scrub_env drops every such variable, so the suite depends only on what it sets itself.
scrub_env() { local v; for v in $(compgen -v); do case "$v" in COGNITO_*|ADMIN_EMAIL*|ADMIN_SUB|INVITATION*|INVITATIONS_*|EMPLOYEE_*|ROLE_CREATED|LIFECYCLE_*|VERIFY_*|DB_HOST|DATA_VOLUME_ID) unset "$v";; esac; done; }
scrub_env
ok()  { PASSES=$((PASSES+1)); echo "PASS $*"; }
bad() { FAILS=$((FAILS+1)); echo "FAIL $*"; }
yes_() { if eval "$2"; then ok "$1"; else bad "$1"; fi; }
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
BIN="$TMP/bin"; mkdir -p "$BIN"; cp "$HERE/fake-aws.sh" "$BIN/aws"; chmod +x "$BIN/aws"
HOSTN=hr-demo.test; CIDR=203.0.113.7/32
NOWR="$(date -u +%s)"; DEADLINE="$(date -u -d "@$((NOWR + 86400 - 120))" +%Y-%m-%dT%H:%M:%SZ)"; DLE="$(date -u -d "$DEADLINE" +%s)"
SHA="$(printf 'b%.0s' $(seq 1 64))"
. "$OPS/lib.sh"; . "$OPS/cert-lib.sh"; set +e   # lib.sh sets -e; the assertions below expect non-zero exits
L() { ( . "$OPS/lib.sh"; "$@" ) 2>&1; }

echo "=== A. the proposed host name against the app's hosted-origin rules and Cognito's URL rules (before any launch)"
for h in hr-demo.test demo.hr.example hr.internal; do yes_ "$h is an acceptable local name" 'valid_local_host "$h"'; done
for h in hr.local hr.localhost localhost hr-demo hr-demo.example.org 1.2.3.4 Hr-Demo.test hr_demo.test; do yes_ "$h is refused as a local name" '! valid_local_host "$h"'; done
yes_ "origin, callback and sign-out URL come from one function: https://$HOSTN, +/api/auth/hosted/callback, +/login" 'origin_urls $HOSTN; [ "$APP_ORIGIN" = https://$HOSTN ] && [ "$CALLBACK_URL" = https://$HOSTN/api/auth/hosted/callback ] && [ "$SIGNED_OUT_URL" = https://$HOSTN/login ]'
yes_ "check_origin accepts $HOSTN" 'check_origin $HOSTN >/dev/null'
for h in localhost hr.localhost 127.0.0.1 'a:8443.test' 'u@hr.test' 'hr.test/x' 'hr.test#f' 'a?b.test'; do yes_ "check_origin refuses '$h' (loopback, port, credential, path, fragment)" '! check_origin "$h" >/dev/null'; done
LONG="$(printf 'a%.0s' $(seq 1 1000)).test"; yes_ "check_origin refuses a URL over Cognito's 1024 characters" '! check_origin "$LONG" >/dev/null'
yes_ "the callback path in lib.sh is the app's CALLBACK_PATH (drift check against HostedRuntimeSettings.java)" 'grep -q "CALLBACK_PATH = \"$CALLBACK_PATH\"" "$ROOT/backend/src/main/java/com/portfolio/hrpayroll/hostedauth/HostedRuntimeSettings.java"'
yes_ "the app still requires redirect-uri == origin + CALLBACK_PATH and a signed-out address on the origin (drift check)" 'grep -q "redirect.toString().equals(origin + CALLBACK_PATH)" "$ROOT/backend/src/main/java/com/portfolio/hrpayroll/hostedauth/HostedRuntimeSettings.java" && grep -q "signedOut.toString().startsWith(origin" "$ROOT/backend/src/main/java/com/portfolio/hrpayroll/hostedauth/HostedRuntimeSettings.java"'
echo "--- the REAL application policy (HostedEndpointPolicy.STRICT, compiled from the repository source) on the same URLs"
if command -v javac >/dev/null 2>&1 && command -v java >/dev/null 2>&1; then
  J="$TMP/java"; mkdir -p "$J/src" "$J/out"; cp "$ROOT/backend/src/main/java/com/portfolio/hrpayroll/hostedauth/HostedEndpointPolicy.java" "$J/src/"
  cat > "$J/src/Probe.java" <<'JEOF'
package com.portfolio.hrpayroll.hostedauth;
import java.net.URI;
public class Probe {
  public static void main(String[] a) {
    int bad = 0;
    for (String u : a) {
      try { HostedEndpointPolicy.STRICT.requireApplicationAddress("probe", URI.create(u)); System.out.println("ACCEPT " + u); }
      catch (RuntimeException e) { System.out.println("REFUSE " + u); }
    }
  }
}
JEOF
  PJ="$J/src/HostedEndpointPolicy.java"; PP="$J/src/Probe.java"; command -v cygpath >/dev/null 2>&1 && { PJ="$(cygpath -m "$PJ")"; PP="$(cygpath -m "$PP")"; J="$(cygpath -m "$J")"; }
  if javac -d "$J/out" "$PJ" "$PP" >/dev/null 2>&1; then
    P="$(java -cp "$J/out" com.portfolio.hrpayroll.hostedauth.Probe "https://$HOSTN" "https://$HOSTN/api/auth/hosted/callback" "https://$HOSTN/login" "http://$HOSTN" "https://u@$HOSTN" "https://$HOSTN/#f" 2>&1 | tr -d '\r')"
    yes_ "the app accepts https://$HOSTN, its callback and its sign-out address" 'printf "%s\n" "$P" | grep -c "^ACCEPT https://$HOSTN" | grep -q "^3$"'
    yes_ "the app refuses http, embedded credentials and a fragment (so the same URLs would be refused at startup)" '[ "$(printf "%s\n" "$P" | grep -c "^REFUSE")" = 3 ]'
  else SKIPS=$((SKIPS+1)); echo "SKIP the application policy could not be compiled here (javac failed); the drift checks above still ran"; fi
else SKIPS=$((SKIPS+1)); echo "SKIP no JDK on this machine; the application policy was only mirrored in shell and drift-checked"; fi

echo "=== B. inputs for CERT_METHOD=local-ca are refused before any AWS call"
CA="$TMP/ca"; export DEMO_HOST=$HOSTN DEMO_DEADLINE_UTC="$DEADLINE"
yes_ "local-ca.sh init succeeds and the CA can be created" 'bash "$OPS/local-ca.sh" init "$CA" >/dev/null 2>&1 && [ -s "$CA/ca/ca.key" ] && [ -s "$CA/ca/ca.pem" ]'
yes_ "local-ca.sh issue succeeds and self-verifies" 'bash "$OPS/local-ca.sh" issue "$CA" >"$TMP/issue.out" 2>&1 && grep -q "^PASS local-ca: leaf verifies" "$TMP/issue.out"'
LEAF="$CA/leaf"; CAPEM="$CA/ca/ca.pem"
yes_ "the leaf directory holds exactly fullchain.pem and privkey.pem; the CA key is elsewhere" '[ "$(ls "$LEAF" | tr "\n" " ")" = "fullchain.pem privkey.pem " ] && [ -s "$CA/ca/ca.key" ]'
yes_ "the CA certificate is name-constrained to the one host and is a CA; the leaf is not" 'openssl x509 -in "$(_cp "$CAPEM")" -noout -ext nameConstraints | grep -q "DNS:$HOSTN" && ! openssl x509 -in "$(_cp "$LEAF/fullchain.pem")" -noout -ext basicConstraints | grep -q "CA:TRUE"'
yes_ "the leaf outlasts the deadline" 'cert_check "$LEAF/fullchain.pem" "$LEAF/privkey.pem" "$HOSTN" "$DLE" >/dev/null'
yes_ "local-ca.sh init refuses a directory inside the repository" '! bash "$OPS/local-ca.sh" init "$ROOT/.local/x-ca" >/dev/null 2>&1; r=$?; rm -rf "$ROOT/.local/x-ca"; [ $r -eq 0 ]'
yes_ "init refuses to overwrite an existing CA key" '! bash "$OPS/local-ca.sh" init "$CA" >/dev/null 2>&1'
CK="$(sed -n 2p "$CA/ca/ca.key")"
yes_ "(sanity) the CA key sample line is non-trivial" '[ "${#CK}" -ge 40 ]'
echo "--- the certificate checks that keep the CA key off EC2"
yes_ "a good leaf passes local_ca_check" 'local_ca_check "$CAPEM" "$LEAF" "$HOSTN" "$DLE" >/dev/null'
cp -r "$LEAF" "$TMP/leaf-extra"; cp "$CA/ca/ca.key" "$TMP/leaf-extra/ca.key"
yes_ "refused: the leaf directory also holds ca.key" '! local_ca_check "$CAPEM" "$TMP/leaf-extra" "$HOSTN" "$DLE" >/dev/null'
cp -r "$LEAF" "$TMP/leaf-chain"; cat "$CAPEM" >> "$TMP/leaf-chain/fullchain.pem"
yes_ "refused: fullchain.pem also carries the CA certificate" '! local_ca_check "$CAPEM" "$TMP/leaf-chain" "$HOSTN" "$DLE" >/dev/null'
cp -r "$LEAF" "$TMP/leaf-key2"; cat "$CA/ca/ca.key" >> "$TMP/leaf-key2/privkey.pem"
yes_ "refused: privkey.pem carries a second key" '! local_ca_check "$CAPEM" "$TMP/leaf-key2" "$HOSTN" "$DLE" >/dev/null'
cat "$CA/ca/ca.key" "$CAPEM" > "$TMP/ca-with-key.pem"
yes_ "refused: the 'CA certificate' file contains a private key" '! local_ca_check "$TMP/ca-with-key.pem" "$LEAF" "$HOSTN" "$DLE" >/dev/null'
yes_ "refused: the teardown deadline is after the CA expires" '! local_ca_check "$CAPEM" "$LEAF" "$HOSTN" "$((NOWR + 90 * 86400))" >/dev/null'
OT="$TMP/other-ca"; bash "$OPS/local-ca.sh" init "$OT" >/dev/null 2>&1
yes_ "refused: a leaf not signed by this CA" '! local_ca_check "$OT/ca/ca.pem" "$LEAF" "$HOSTN" "$DLE" >/dev/null'
openssl req -x509 -newkey rsa:2048 -nodes -keyout "$(_cp "$TMP/free.key")" -out "$(_cp "$TMP/free.pem")" -days 5 -subj "/CN=free" -addext "basicConstraints=critical,CA:TRUE" >/dev/null 2>&1
yes_ "refused: a CA with no name constraint (it would be trusted for every site)" '! local_ca_check "$TMP/free.pem" "$LEAF" "$HOSTN" "$DLE" >/dev/null'
echo "--- a name-constrained CA cannot be used to certify another name (checked with openssl's own verifier)"
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$(_cp "$TMP/evil.key")" 2>/dev/null; printf 'subjectAltName=DNS:bank.example.com\n' > "$TMP/evil.ext"
openssl req -new -key "$(_cp "$TMP/evil.key")" -subj "/CN=bank.example.com" -out "$(_cp "$TMP/evil.csr")" 2>/dev/null
openssl x509 -req -in "$(_cp "$TMP/evil.csr")" -CA "$(_cp "$CAPEM")" -CAkey "$(_cp "$CA/ca/ca.key")" -CAcreateserial -CAserial "$(_cp "$TMP/evil.srl")" -days 2 -extfile "$(_cp "$TMP/evil.ext")" -out "$(_cp "$TMP/evil.pem")" >/dev/null 2>&1
yes_ "a certificate this CA signs for bank.example.com does not verify" '! openssl verify -CAfile "$(_cp "$CAPEM")" -purpose sslserver "$(_cp "$TMP/evil.pem")" 2>&1 | grep -q ": OK$"'

new_env() { RUNS="$TMP/runs-$1"; FDIR="$TMP/fake-$1"; LOG="$TMP/calls-$1.log"; mkdir -p "$RUNS/images" "$FDIR"; : > "$LOG"; for i in migrate backend frontend; do printf '%s' "$i" > "$RUNS/images/$i.tar.gz"; done; }
COMMON_ENV() { echo "FAKE_BRANDING_CHECKS=$OPS/branding/checks.tsv HOSTED_DEMO_RUNS_DIR=$RUNS RDS_REHEARSAL_RUNS_DIR=$RUNS EXPECTED_ACCOUNT_ID=123456789012 ASSUME_YES=1 FAKE_LOG=$LOG FAKE_DIR=$FDIR FAKE_DBID=hrp-demo-x
  SSM_ONLINE_ATTEMPTS=2 SSM_POLL_SECONDS=0 READY_POLL_ATTEMPTS=2 READY_POLL_SECONDS=0 SSM_STAGE_POLL_ATTEMPTS=2 SSM_STAGE_POLL_SECONDS=0 PGROUP_SYNC_ATTEMPTS=2 PGROUP_SYNC_SECONDS=0 ENI_WAIT_ATTEMPTS=1 ENI_WAIT_SECONDS=0 CERT_DNS_ATTEMPTS=2 CERT_DNS_SECONDS=0"; }
E() { env $(COMMON_ENV) PATH="$BIN:$PATH" "$@"; }
LENV="DEMO_HOST=$HOSTN ALLOWED_HTTPS_CIDR=$CIDR DEMO_DEADLINE_UTC=$DEADLINE CERT_METHOD=local-ca CERT_DIR=$LEAF LOCAL_CA_CERT=$CAPEM COMPOSE_VERSION=v2.40.3 COMPOSE_SHA256=$SHA"
refuse() { local label="$1"; shift; new_env "r$RANDOM"; OUT="$(E $LENV "$@" FAKE_SCENARIO=ok bash "$OPS/10-launch.sh" 2>&1)"; RC=$?
  yes_ "$label: refused and the AWS stand-in was never called" '[ "$RC" -ne 0 ] && [ ! -s "$LOG" ]'; }
refuse "a /24 for local-ca (one viewer only)" ALLOWED_HTTPS_CIDR=203.0.113.0/24
refuse "open HTTPS for local-ca" ALLOWED_HTTPS_CIDR=0.0.0.0/0 ALLOW_OPEN_HTTPS=yes
refuse "a public-looking name for local-ca" DEMO_HOST=hr-demo.example.org
refuse "a .local name" DEMO_HOST=hr-demo.local
refuse "a .localhost name" DEMO_HOST=hr-demo.localhost
refuse "no CA certificate given" LOCAL_CA_CERT=
refuse "a certificate directory holding ca.key" CERT_DIR="$TMP/leaf-extra"
refuse "a certificate for a different name" DEMO_HOST=other.test
refuse "the CA's own key where the CA certificate is expected" LOCAL_CA_CERT="$TMP/ca-with-key.pem"
new_env r2; OUT="$(E DEMO_HOST=$HOSTN ALLOWED_HTTPS_CIDR=$CIDR DEMO_DEADLINE_UTC=$DEADLINE CERT_METHOD=dns01-file CERT_DIR=$LEAF COMPOSE_VERSION=v2.40.3 COMPOSE_SHA256=$SHA FAKE_SCENARIO=ok bash "$OPS/10-launch.sh" 2>&1)"; RC=$?
yes_ "a .test name with a public method (dns01-file) is refused: no public CA can certify it" '[ "$RC" -ne 0 ] && [ ! -s "$LOG" ] && printf "%s" "$OUT" | grep -q "use CERT_METHOD=local-ca"'

yes_ "ISOLATION: stray COGNITO_POOL_ID, ADMIN_EMAIL and invitation variables from the caller's shell are dropped before any script runs" '( export COGNITO_POOL_ID=ap-southeast-1_Stray ADMIN_EMAIL=stray@example.org INVITATIONS_USED=yes COGNITO_CLIENT_ID=x; scrub_env; [ -z "${COGNITO_POOL_ID:-}${ADMIN_EMAIL:-}${INVITATIONS_USED:-}${COGNITO_CLIENT_ID:-}" ] )'
echo "=== C. a healthy local-ca launch, certificate stage, Cognito"
new_env c; OUT="$(E $LENV FAKE_SCENARIO=ok bash "$OPS/10-launch.sh" 2>&1)"; RC=$?; RD="$(ls -d "$RUNS"/d*-* 2>/dev/null | head -1)"; RID="$(basename "${RD:-none}")"
[ "$RC" -eq 0 ] && ok "10-launch.sh completes with CERT_METHOD=local-ca" || { bad "launch exit $RC"; printf '%s\n' "$OUT" | tail -6; }
st() { sed -n "s/^$1=//p" "$RD/state.env" | tail -1; }
yes_ "the only inbound rules ever authorized: TCP 443 from $CIDR and the database port; never 80, 22 or 0.0.0.0/0" 'I="$(grep authorize-security-group-ingress "$LOG")"; [ "$(printf "%s\n" "$I" | grep -c .)" = 2 ] && printf "%s\n" "$I" | grep -q "FromPort=443,ToPort=443,IpRanges=\[{CidrIp=$CIDR" && ! printf "%s\n" "$I" | grep -qE "FromPort=(80|22)|0\.0\.0\.0/0" && [ "$(cat "$FDIR/ingress")" = "443 $CIDR" ]'
yes_ "no DNS record is asked for; the hosts line and local-ca.sh are named instead" '! printf "%s" "$OUT" | grep -q "create   $HOSTN   A" && printf "%s" "$OUT" | grep -q "NO DNS RECORD" && printf "%s" "$OUT" | grep -q "hosts line: 198.51.100.7 $HOSTN"'
yes_ "the origin is recorded once, as https://$HOSTN" '[ "$(st URL_ORIGIN)" = "https://$HOSTN" ] && [ "$(st DEMO_HOST_NAME)" = "$HOSTN" ]'
yes_ "the host's run.env carries the same name the stack's origin and redirect are built from" 'grep -q "^DEMO_HOST=$HOSTN$" "$RD/run.env" && grep -q "APP_HOSTED_APP_ORIGIN=https://\$DEMO_HOST" "$OPS/host-stages.sh" && grep -q "APP_HOSTED_REDIRECT_URI=https://\$DEMO_HOST$CALLBACK_PATH" "$OPS/host-stages.sh" && grep -q "APP_HOSTED_SIGNED_OUT_URI=https://\$DEMO_HOST$SIGNED_OUT_PATH" "$OPS/host-stages.sh"'
: > "$LOG"; OUT="$(E FAKE_SCENARIO=ok bash "$OPS/20-cognito.sh" "$RID" 2>&1)"; RC=$?
yes_ "20-cognito.sh registers exactly the callback and sign-out URLs of that origin" '[ "$RC" -eq 0 ] && grep "create-user-pool-client" "$LOG" | grep -q -- "--callback-urls https://$HOSTN$CALLBACK_PATH " && grep "create-user-pool-client" "$LOG" | grep -q -- "--logout-urls https://$HOSTN$SIGNED_OUT_PATH"'
yes_ "no other host name appears in any Cognito call" '! grep "cognito-idp" "$LOG" | grep -o "https://[a-z0-9.-]*" | grep -v "^https://$HOSTN$" | grep -v "amazoncognito" | grep -q .'
: > "$LOG"; OUT="$(E FAKE_SCENARIO=ok CERT_DIR=$LEAF LOCAL_CA_CERT=$CAPEM bash "$OPS/30-certificate.sh" "$RID" 2>&1)"; RC=$?
[ "$RC" -eq 0 ] && ok "30-certificate.sh completes with local-ca" || { bad "30-certificate exit $RC"; printf '%s\n' "$OUT" | tail -5; }
yes_ "local-ca: no ingress call, no DNS wait or warning" '! grep -q "security-group-ingress" "$LOG" && ! printf "%s" "$OUT" | grep -q "^WARN" && printf "%s" "$OUT" | grep -q "^INFO local-ca: no DNS record"'
yes_ "local-ca: the host stage gets LOCAL_CA=yes, and only fullchain.pem, privkey.pem and the PUBLIC ca.pem are uploaded" 'grep -q "LOCAL_CA=yes" "$RD/ssm-cert-install.json" && [ "$(grep "s3 cp" "$LOG" | grep -c "secrets/tls/")" = 3 ] && grep "s3 cp" "$LOG" | grep -q "secrets/tls/ca.pem"'
yes_ "the CA KEY is never uploaded, never named in a call, never in state or run files" '! grep -q "ca\.key" "$LOG" && ! grep -rqF "$CK" "$LOG" "$RUNS" "$FDIR"'
yes_ "all three certificate objects are removed and verified gone; the end state is exactly 443 from $CIDR" 'printf "%s" "$OUT" | grep -q "certificate objects are gone" && [ "$(cat "$FDIR/ingress")" = "443 $CIDR" ] && [ "$(st TLS_OBJECTS_REMOVED)" = yes ]'
yes_ "host side: the CA certificate is checked for a key and stored apart from the proxy's key material (static check)" 'grep -q "contains a key" "$OPS/host-stages.sh" && grep -q "local-ca.pem" "$OPS/host-stages.sh" && grep -q "cacert" "$OPS/host-stages.sh"'
yes_ "host side: the verified HTTPS check never uses -k or --insecure" '! grep -nE "curl[^|]* (-k|--insecure)( |$)" "$OPS/host-stages.sh" | grep -q .'
: > "$LOG"; OUT="$(E FAKE_SCENARIO=tls-lingers CERT_DIR=$LEAF LOCAL_CA_CERT=$CAPEM bash "$OPS/30-certificate.sh" "$RID" 2>&1)"; RC=$?
yes_ "a certificate object left behind fails the step (local-ca too)" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "still in the bucket"'
: > "$LOG"; OUT="$(E FAKE_SCENARIO=ok CERT_DIR=$TMP/leaf-extra LOCAL_CA_CERT=$CAPEM bash "$OPS/30-certificate.sh" "$RID" 2>&1)"; RC=$?
yes_ "30-certificate.sh also refuses a directory holding ca.key, before uploading anything" '[ "$RC" -ne 0 ] && ! grep -q "s3 cp" "$LOG"'

echo "=== D. the smoke test requires normal certificate verification"
REALSSL="$(command -v openssl)"
cat > "$BIN/curl" <<'CEOF'
#!/bin/sh
echo "$*" >> "$CURL_LOG"
case "$*" in
  *--version*) printf 'curl 8.0.0 (x86_64-pc-mingw64) %s\n' "${STUB_CURL_SSL:-libcurl/8.0.0 OpenSSL/3.0.0}"; exit 0 ;;
  *"http://"*) exit 7 ;;
  *remote_ip*) printf '%s' "$STUB_IP" ;;
  *"-D -"*) case "$*" in *"Sec-Fetch-Site: same-origin"*"__Host-hrp_attempt="*"?attempt="*) ;; *) printf 'HTTP/1.1 302 Found\r\nLocation: https://%s/login\r\n%b\r\n' "$STUB_HOST" "${STUB_BARE_COOKIE:-}"; exit 0 ;; esac
             printf 'HTTP/1.1 302 Found\r\nLocation: https://x.auth.ap-southeast-1.amazoncognito.com/oauth2/authorize?code_challenge_method=S256&redirect_uri=https%%3A%%2F%%2F%s%%2Fapi%%2Fauth%%2Fhosted%%2Fcallback\r\n\r\n' "$STUB_HOST" ;;
  *http_code*) case "$*" in *api/auth/me*) printf 401 ;; *) printf 200 ;; esac ;;
esac
exit 0
CEOF
printf '#!/bin/sh\nif [ "$1" = s_client ]; then cat "%s"; exit 0; fi\nexec "%s" "$@"\n' "$LEAF/fullchain.pem" "$REALSSL" > "$BIN/openssl"
printf '#!/bin/sh\necho "$*" >> "$CURL_LOG"\nif [ "$STUB_PS" = pass ]; then echo "PASS $STUB_HOST resolves (hosts file) to $STUB_IP"; echo "PASS https://$STUB_HOST/ answers 200 with the certificate and host name verified by the Windows store"; else echo "FAIL https://$STUB_HOST/ failed: The remote certificate is invalid"; fi\n' > "$BIN/powershell.exe"
chmod +x "$BIN/curl" "$BIN/openssl" "$BIN/powershell.exe"
smoke() { # ps-mode ; leaves SOUT, SRC and CURL_LOG
  export CURL_LOG="$TMP/curl.log"; : > "$CURL_LOG"
  SOUT="$(env HOSTED_DEMO_RUNS_DIR="$RUNS" PATH="$BIN:$PATH" CURL_LOG="$CURL_LOG" STUB_IP=198.51.100.7 STUB_HOST="$HOSTN" STUB_PS="$1" ${2:+SMOKE_POWERSHELL=no-such-powershell} LOCAL_CA_CERT="$CAPEM" bash "$OPS/50-smoke.sh" "$RID" 2>&1)"; SRC=$?
}
smoke pass
yes_ "with the Windows-store check passing, every automated smoke item passes (exit 0)" '[ "$SRC" -eq 0 ] && ! printf "%s" "$SOUT" | grep -q "^FAIL"'
yes_ "the Windows-store script was run for this host and the Elastic IP" 'grep -q -- "-DemoHost $HOSTN -ExpectedIp 198.51.100.7" "$CURL_LOG"'
yes_ "curl verified against the demo CA certificate and never skipped verification (-k / --insecure)" 'grep -q -- "--cacert $CAPEM" "$CURL_LOG" && ! grep -qE -- "(^| )(-k|--insecure)( |$)" "$CURL_LOG"'
yes_ "a sign-in start without the same-origin header is checked to change nothing" 'printf "%s" "$SOUT" | grep -q "^PASS a sign-in start that is not same-origin"'
export STUB_BARE_COOKIE='Set-Cookie: __Host-hrp_session=x\r\n'; smoke pass; unset STUB_BARE_COOKIE
yes_ "a host that sets a cookie on a start that is not same-origin FAILS the smoke test" '[ "$SRC" -ne 0 ] && printf "%s" "$SOUT" | grep -q "^FAIL a sign-in start without Sec-Fetch-Site"'
echo "--- Schannel curl: revocation best-effort, verification kept"
yes_ "an OpenSSL curl gets no --ssl-revoke-best-effort" '! grep -q -- "--ssl-revoke-best-effort" "$CURL_LOG" && ! printf "%s" "$SOUT" | grep -q "^INFO curl uses Schannel"'
sch() { export CURL_LOG="$TMP/curl.log"; : > "$CURL_LOG"; SOUT="$(env HOSTED_DEMO_RUNS_DIR="$RUNS" PATH="$BIN:$PATH" CURL_LOG="$CURL_LOG" STUB_IP=198.51.100.7 STUB_HOST="$HOSTN" STUB_PS=pass STUB_CURL_SSL="${1:-Schannel}" LOCAL_CA_CERT="$CAPEM" bash "$OPS/50-smoke.sh" "$RID" 2>&1)"; SRC=$?; }
sch Schannel
yes_ "a Schannel curl with the local CA passes (exit 0)" '[ "$SRC" -eq 0 ] && ! printf "%s" "$SOUT" | grep -q "^FAIL"'
yes_ "every curl call carries --ssl-revoke-best-effort AND --cacert, and none is -k, --insecure or --ssl-no-revoke" '[ "$(grep -c -- "--ssl-revoke-best-effort" "$CURL_LOG")" -ge 4 ] && [ "$(grep -c -- "--ssl-revoke-best-effort" "$CURL_LOG")" = "$(grep -c -- "--cacert $CAPEM" "$CURL_LOG")" ] && ! grep -qE -- "(^| )(-k|--insecure|--ssl-no-revoke)( |$)" "$CURL_LOG"'
yes_ "the Schannel relaxation is announced as an INFO line" 'printf "%s" "$SOUT" | grep -q "^INFO curl uses Schannel"'
yes_ "the independent Windows-store check still runs with a Schannel curl" 'grep -q -- "smoke-system-trust" "$CURL_LOG" || grep -q -- "-DemoHost" "$CURL_LOG"'
sch schannel
yes_ "the Schannel match is case-insensitive" 'grep -q -- "--ssl-revoke-best-effort" "$CURL_LOG"'
export STUB_PS=fail; SOUT="$(env HOSTED_DEMO_RUNS_DIR="$RUNS" PATH="$BIN:$PATH" CURL_LOG="$CURL_LOG" STUB_IP=198.51.100.7 STUB_HOST="$HOSTN" STUB_PS=fail STUB_CURL_SSL=Schannel LOCAL_CA_CERT="$CAPEM" bash "$OPS/50-smoke.sh" "$RID" 2>&1)"; SRC=$?
yes_ "a Schannel curl does not hide a failing Windows-store check (still FAILS)" '[ "$SRC" -ne 0 ] && printf "%s" "$SOUT" | grep -q "^FAIL"'
yes_ "static: the flag appears only behind a Schannel test; 50-smoke.sh never uses -k, --insecure or --ssl-no-revoke" 'grep -q "curl --version.*schannel.*--ssl-revoke-best-effort" "$OPS/50-smoke.sh" && ! grep -v "^ *#" "$OPS/50-smoke.sh" | grep -E "(^| )(-k|--insecure|--ssl-no-revoke)( |$)" | grep -qv "never"'
smoke fail
yes_ "if the Windows store does not trust the certificate, the smoke test FAILS (exit non-zero)" '[ "$SRC" -ne 0 ] && printf "%s" "$SOUT" | grep -q "^FAIL"'
smoke pass hidden
yes_ "without a way to run the Windows-store check the smoke test fails rather than passing on curl alone" '[ "$SRC" -ne 0 ] && printf "%s" "$SOUT" | grep -q "^FAIL local-ca: run windows/smoke-system-trust.ps1"'
export STUB_IP=198.51.100.99; SOUT="$(env HOSTED_DEMO_RUNS_DIR="$RUNS" PATH="$BIN:$PATH" CURL_LOG="$CURL_LOG" STUB_IP=198.51.100.99 STUB_HOST="$HOSTN" STUB_PS=pass LOCAL_CA_CERT="$CAPEM" bash "$OPS/50-smoke.sh" "$RID" 2>&1)"; SRC=$?
yes_ "a hosts line pointing at a stale address fails the smoke test" '[ "$SRC" -ne 0 ] && printf "%s" "$SOUT" | grep -q "^FAIL $HOSTN connected to"'
PS1="$OPS/windows/smoke-system-trust.ps1"
yes_ "the PowerShell check sets no certificate callback and skips no verification" '! grep -qiE "SkipCertificateCheck|ServerCertificateValidationCallback|CertificatePolicy|TrustAllCerts" "$PS1"'

echo "=== E. documented commands (printed, never run) and teardown"
CMDS="$(HOSTED_DEMO_RUNS_DIR="$RUNS" bash "$OPS/local-ca.sh" commands "$CA" "$RID" 2>&1)"
yes_ "the commands name the host, the Elastic IP, a hosts marker, and the CA's SHA-1 thumbprint for add and remove" 'printf "%s" "$CMDS" | grep -q "198.51.100.7 $HOSTN # hrp-demo" && printf "%s" "$CMDS" | grep -q "notmatch .# hrp-demo" && [ "$(printf "%s" "$CMDS" | grep -cE "[0-9A-F]{40}")" -ge 3 ]'
yes_ "the removal section removes the hosts line and the CA from the user store" 'printf "%s" "$CMDS" | grep -q "Where-Object" && printf "%s" "$CMDS" | grep -q "certutil -user -delstore Root" && printf "%s" "$CMDS" | grep -q "certutil -user -addstore Root"'
yes_ "the commands print no key material" '! printf "%s" "$CMDS" | grep -q "PRIVATE KEY" && ! printf "%s" "$CMDS" | grep -qF "$CK"'
yes_ "teardown reminds the owner to remove the hosts line and the CA, and to wipe the CA key" 'OUT="$(E FAKE_SCENARIO=ok bash "$OPS/90-teardown.sh" "$RID" --yes 2>&1)"; printf "%s" "$OUT" | grep -q "no DNS record exists" && printf "%s" "$OUT" | grep -q "local-ca.sh wipe"'
yes_ "wipe needs --yes and then removes the CA key" '! bash "$OPS/local-ca.sh" wipe "$CA" >/dev/null 2>&1 && [ -s "$CA/ca/ca.key" ] && bash "$OPS/local-ca.sh" wipe "$CA" --yes >/dev/null 2>&1 && [ ! -e "$CA" ]'
echo "--- Windows script syntax"
if command -v powershell.exe >/dev/null 2>&1; then
  PE="$(powershell.exe -NoProfile -Command "\$e=\$null;\$t=\$null;[void][System.Management.Automation.Language.Parser]::ParseFile('$(cygpath -w "$PS1")',[ref]\$t,[ref]\$e); \$e.Count" 2>&1 | tr -d '\r')"; yes_ "smoke-system-trust.ps1 parses with no errors" '[ "$PE" = 0 ]'
else SKIPS=$((SKIPS+1)); echo "SKIP no PowerShell here; the script was not parsed"; fi

echo; echo "local-ca tests: $PASSES passed, $FAILS failed, $SKIPS skipped"
[ "$FAILS" -eq 0 ]
