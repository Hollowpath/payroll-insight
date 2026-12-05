#!/usr/bin/env bash
# OFFLINE focused checks of the runner readiness gate's trust-store HTTPS check and of the teardown hint it prints. No network, no AWS, no Docker:
# `curl`, `docker`, `aws` and `sleep` are shims on PATH, and the REAL runner-ready.sh and the REAL ready-lib.sh (ready_gate) run against them.
#   1. a transient failure (timeout, DNS) that recovers on a later attempt passes, and says it recovered;
#   2. a persistent failure fails closed (exit 1, FAIL line with the last curl exit code, category and HTTP status);
#   3. non-transient failures (TLS, HTTP 404) are not retried but still fail; HTTP 503 is retried;
#   4. the output holds the exit code and a fixed category only: never curl's error text, the URL or an address;
#   5. through ready_gate, a persistent failure stops BEFORE RDS (die) and prints the HOSTED teardown path for a hosted run, the rehearsal's otherwise.
# Run from Git Bash:  bash ops/rds-rehearsal/tests/test-ready-https.sh
set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"; REH="$HERE/.."; HOSTED="$REH/../hosted-demo"
FAILS=0; PASSES=0
ok()  { PASSES=$((PASSES+1)); echo "PASS $*"; }
bad() { FAILS=$((FAILS+1)); echo "FAIL $*"; }
eq()  { if [ "$2" = "$3" ]; then ok "$1"; else bad "$1 (got '$2', expected '$3')"; fi; }
has() { case "$2" in *"$3"*) ok "$1";; *) bad "$1 (missing '$3')";; esac; }
hasnt() { case "$2" in *"$3"*) bad "$1 (found '$3')";; *) ok "$1";; esac; }
W="$(mktemp -d)"; trap 'rm -rf "$W"' EXIT; SH="$W/bin"; mkdir -p "$SH"

# ---- shims ----
# curl: SCRIPT is a space-separated list of "exit:http" results, one per call; the last repeats. It prints curl-style error text on stderr (which must never surface).
cat > "$SH/curl" <<'EOS'
#!/bin/bash
n=$(( $(cat "$SHIM_STATE/n" 2>/dev/null || echo 0) + 1 )); echo "$n" > "$SHIM_STATE/n"
set -- $SHIM_SCRIPT; i=$n; [ "$i" -gt "$#" ] && i=$#; r="${!i}"; rc="${r%%:*}"; code="${r##*:}"
[ "$rc" != 0 ] && echo "curl: ($rc) SYNTHETIC-CURL-ERROR-TEXT truststore.pki.rds.amazonaws.com 203.0.113.7" >&2
printf '%s' "$code"; exit "$rc"
EOS
printf '#!/bin/bash\n:\n' > "$SH/sleep"
cat > "$SH/docker" <<'EOS'
#!/bin/bash
case "$1" in info) exit 0;; version) echo 25.0.0;; compose) echo 2.0.0;; esac; exit 0
EOS
cat > "$SH/aws" <<'EOS'
#!/bin/bash
case "$*" in *head-object*) echo "$SHIM_SIZE";; esac; exit 0
EOS
chmod +x "$SH"/*
export SHIM_STATE="$W/state"; mkdir -p "$SHIM_STATE"; ART="$W/art.bin"; printf '0123456789' > "$ART"; export SHIM_SIZE=10

run_ready() { # SCRIPT [env...] -> OUT, RC, CALLS (curl calls)
  local script="$1"; shift; rm -f "$SHIM_STATE/n"
  OUT="$(env SHIM_SCRIPT="$script" PATH="$SH:$PATH" READY_DOCKER_POLL=0 READY_HTTPS_PAUSE=0 "$@" bash "$REH/runner-ready.sh" bucket ap-southeast-1 "k=10" need=compose 2>&1)"; RC=$?
  CALLS="$(cat "$SHIM_STATE/n" 2>/dev/null || echo 0)"
}
secret_text() { case "$OUT" in *SYNTHETIC-CURL-ERROR-TEXT*|*203.0.113.7*|*amazonaws.com*) return 0;; esac; return 1; }

echo "=== 1. a transient failure that recovers"
run_ready "28:000 28:000 0:200"
eq "timeout twice, then success: exit 0" "$RC" 0
eq "three attempts were made" "$CALLS" 3
has "attempt 1 line: curl exit 28, category timeout, HTTP 000" "$OUT" "INFO trust store HTTPS attempt 1 of 3: curl exit 28, category timeout, HTTP 000"
has "it says it recovered" "$OUT" "INFO trust store HTTPS: recovered on attempt 3 of 3"
has "and PASSes with the attempt count" "$OUT" "PASS outbound HTTPS reaches the RDS trust store host (attempt 3 of 3, HTTP 200)"
hasnt "no FAIL line" "$OUT" "FAIL "
run_ready "6:000 0:200"; eq "DNS failure then success: exit 0" "$RC" 0; has "category dns" "$OUT" "curl exit 6, category dns"
run_ready "0:200"; eq "success on the first attempt: one call, exit 0" "$RC/$CALLS" "0/1"

echo "=== 2. a persistent failure fails closed"
run_ready "28:000"
eq "timeouts on every attempt: exit 1" "$RC" 1
eq "bounded: exactly three attempts" "$CALLS" 3
has "FAIL line carries the last exit code, category and HTTP status" "$OUT" "FAIL outbound HTTPS to the RDS trust store host failed after 3 attempt(s) (last: curl exit 28, category timeout, HTTP 000"
hasnt "no PASS for the trust store" "$OUT" "PASS outbound HTTPS"
run_ready "6:000"; eq "persistent DNS failure: exit 1, category dns" "$RC" 1; has "dns named" "$OUT" "last: curl exit 6, category dns"
run_ready "7:000"; has "connect failure named" "$OUT" "category connect"
run_ready "56:000"; has "reset named" "$OUT" "category reset"
run_ready "28:000" READY_HTTPS_TRIES=2; eq "the bound is configurable (2)" "$CALLS" 2

echo "=== 3. non-transient failures are not retried, and still fail"
run_ready "60:000"; eq "TLS verification failure: one attempt, exit 1" "$RC/$CALLS" "1/1"; has "category tls" "$OUT" "curl exit 60, category tls"
run_ready "35:000"; eq "TLS handshake failure: one attempt" "$CALLS" 1
run_ready "22:404"; eq "HTTP 404: one attempt, exit 1" "$RC/$CALLS" "1/1"; has "category http with the status" "$OUT" "curl exit 22, category http, HTTP 404"
run_ready "22:503 22:503 0:200"; eq "HTTP 503 is retried and recovers" "$RC/$CALLS" "0/3"
run_ready "22:503"; eq "persistent HTTP 503 fails after three attempts" "$RC/$CALLS" "1/3"
run_ready "22:429 0:200"; eq "HTTP 429 is retried" "$RC/$CALLS" "0/2"

echo "=== 4. nothing but the exit code, a fixed category and the status is printed"
run_ready "28:000"; secret_text && bad "curl error text, the host or an address reached the output" || ok "persistent failure output holds no curl error text, host name or address"
run_ready "0:200 "; secret_text && bad "passing output leaked" || ok "passing output holds none either"
case "$(grep -c '^PASS session manager command ran' <<<"$OUT")" in 1) ok "the first PASS line the gate looks for is still printed";; *) bad "first PASS line missing";; esac

echo "=== 5. ready_gate: a persistent failure stops BEFORE RDS and prints the right teardown path"
GATE() { # label SCRIPT [READY_TEARDOWN_CMD-set-by-hosted: yes|no]  -> GOUT, GRC, RDS_TOUCHED
  local label="$1" script="$2" hosted="$3"; local d="$W/gate-$label"; mkdir -p "$d"; rm -f "$SHIM_STATE/n"
  GOUT="$( ( export SHIM_SCRIPT="$script" PATH="$SH:$PATH" READY_DOCKER_POLL=0 READY_HTTPS_PAUSE=0
      HERE="$REH"; IMG_DIR="$W"; RUN_DIR="$d"; RUN_ID=run-xyz; INSTANCE_ID=i-synthetic; BUCKET=bucket; REGION=ap-southeast-1; ROLE_NAME=r; RT_PUB=rt; SG_RUNNER=sg
      SSM_ONLINE_ATTEMPTS=1 SSM_POLL_SECONDS=0 READY_POLL_ATTEMPTS=1 READY_POLL_SECONDS=0
      say() { echo "== $*"; }; die() { echo "DIE: $*"; exit 1; }; fileurl() { echo "file://$1"; }
      RDS_FILE="$d/rds-touched"
      awsr() { case "$*" in
          *"describe-instance-information"*PingStatus*) echo Online;;
          *"rds "*) : > "$RDS_FILE";;
          *"ssm send-command"*) out="$(env SHIM_SCRIPT="$SHIM_SCRIPT" bash "$REH/runner-ready.sh" bucket ap-southeast-1 "images/x.tar.gz=10" need=compose 2>&1)"; echo $? > "$d/exit"; printf '%s\n' "$out" > "$d/stdout"; echo cmd-1;;
          *"get-command-invocation"*Status*) [ "$(cat "$d/exit")" = 0 ] && echo Success || echo Failed;;
          *"StandardOutputContent"*) cat "$d/stdout";;
          *) :;; esac; }
      [ "$hosted" = yes ] && READY_TEARDOWN_CMD="bash ops/hosted-demo/90-teardown.sh"
      . "$REH/ready-lib.sh"; READY_ARTIFACTS=("images/x.tar.gz=$ART"); BUCKET=bucket
      runner_diagnostics() { :; }
      ready_gate; echo "GATE-PASSED" ) 2>&1 )"; GRC=$?
  [ -e "$d/rds-touched" ] && RDS_TOUCHED=yes || RDS_TOUCHED=no
}
GATE hostedfail "28:000" yes
[ -n "${SHOW:-}" ] && printf "%s
" "$GOUT" | cut -c1-260
eq "hosted run, persistent failure: the gate dies (non-zero)" "$GRC" 1
has "the https line is in the output the owner reads" "$GOUT" "FAIL outbound HTTPS to the RDS trust store host failed after 3 attempt(s) (last: curl exit 28, category timeout"
has "it stops before RDS" "$GOUT" "STOPPED BEFORE RDS"
has "and prints the HOSTED teardown path with the run id" "$GOUT" "Teardown: bash ops/hosted-demo/90-teardown.sh run-xyz"
hasnt "never the rehearsal's path on a hosted run" "$GOUT" "rds-rehearsal/90-teardown.sh"
hasnt "the gate did not pass" "$GOUT" "GATE-PASSED"
eq "no RDS call was made" "$RDS_TOUCHED" no
GATE rehfail "28:000" no
has "rehearsal run: the rehearsal's teardown path is kept" "$GOUT" "Teardown: bash ops/rds-rehearsal/90-teardown.sh run-xyz"
hasnt "and not the hosted one" "$GOUT" "hosted-demo/90-teardown.sh"
GATE hostedok "28:000 28:000 0:200" yes
eq "hosted run, transient failure that recovers: the gate passes" "$GRC" 0
has "GATE-PASSED reached" "$GOUT" "GATE-PASSED"
has "and it logged the recovery" "$GOUT" "recovered on attempt 3 of 3"
echo "--- static"
grep -q 'READY_TEARDOWN_CMD="bash ops/hosted-demo/90-teardown.sh"' "$HOSTED/lib.sh" && ok "ops/hosted-demo/lib.sh sets the hosted teardown command for the readiness gate" || bad "hosted lib.sh does not set it"
if grep -q 'rds-rehearsal/90-teardown.sh' "$REH/ready-lib.sh" && ! grep -q 'die ".*rds-rehearsal/90-teardown.sh' "$REH/ready-lib.sh"; then ok "ready-lib.sh holds the rehearsal path only as the default, not in a die message"; else bad "ready-lib.sh still hardcodes the rehearsal path in a die message"; fi

echo; echo "ready https tests: $PASSES passed, $FAILS failed"
[ "$FAILS" -eq 0 ]
