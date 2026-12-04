#!/usr/bin/env bash
# OFFLINE focused checks for the setting probe (ops/rds-rehearsal/probe-lib.sh) and for the verdicts the runner derives from it.
# No AWS, no database, no Docker: the SQL runner is a fake function that emits a chosen stdout, stderr and exit status.
# Run: bash ops/rds-rehearsal/tests/test-probe-setting.sh
set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
. "$HERE/../probe-lib.sh"
FAILS=0; PASSES=0
ok()  { PASSES=$((PASSES+1)); echo "PASS $*"; }
bad() { FAILS=$((FAILS+1)); echo "FAIL $*"; }
eq()  { if [ "$2" = "$3" ]; then ok "$1"; else bad "$1 (got '$2', expected '$3')"; fi; }
has() { case "$2" in *"$3"*) ok "$1";; *) bad "$1 (missing '$3' in '$2')";; esac; }
hasnt() { case "$2" in *"$3"*) bad "$1 (found '$3' in '$2')";; *) ok "$1";; esac; }

# the fake SQL runner: FAKE_OUT / FAKE_ERR are printf %b strings, FAKE_RC the exit status
fake() { [ -z "${FAKE_OUT-}" ] || printf '%b' "$FAKE_OUT"; [ -z "${FAKE_ERR-}" ] || printf '%b' "$FAKE_ERR" >&2; return "${FAKE_RC:-0}"; }
run_bool() { FAKE_OUT="$1" FAKE_ERR="${2-}" FAKE_RC="${3:-0}"; export FAKE_OUT FAKE_ERR FAKE_RC; probe_bool rds.force_ssl fake; }

echo "--- enabled"
run_bool 'on\n';        eq "'on' is enabled" "$PROBE_KIND" enabled;  eq "exact value kept (on)" "$PROBE_VALUE" on
run_bool '1\n';         eq "'1' is enabled" "$PROBE_KIND" enabled;   eq "exact value kept (1)" "$PROBE_VALUE" 1
run_bool 'on\r\n';      eq "CRLF 'on' is enabled" "$PROBE_KIND" enabled; eq "CR removed from the value" "$PROBE_VALUE" on
run_bool '  ON  \n';    eq "spaces and case: enabled" "$PROBE_KIND" enabled
run_bool 'true\n';      eq "'true' is enabled" "$PROBE_KIND" enabled
run_bool 'on\nextra\n'; eq "first line wins (enabled)" "$PROBE_KIND" enabled; has "extra lines are reported" "$PROBE_DETAIL" "2 non-empty lines"
echo "--- disabled"
run_bool 'off\n';       eq "'off' is disabled" "$PROBE_KIND" disabled; eq "exact value kept (off)" "$PROBE_VALUE" off
run_bool '0\r\n';       eq "CRLF '0' is disabled" "$PROBE_KIND" disabled
echo "--- empty output (the query succeeded and printed nothing)"
run_bool '';            eq "no output is 'empty'" "$PROBE_KIND" empty;  has "empty detail says so" "$PROBE_DETAIL" "printed nothing"
EMPTY_KIND="$PROBE_KIND"
run_bool '\n\r\n  \n'; eq "blank lines only is 'empty'" "$PROBE_KIND" empty
run_bool '' 'NOTICE: something\n'; has "stderr is included when the output is empty" "$PROBE_DETAIL" "NOTICE: something"
echo "--- query failure (non-zero exit) is a different outcome from empty output"
run_bool '' 'ERROR:  unrecognized configuration parameter "rds.force_ssl"\n' 1
eq "non-zero exit is 'query-failed'" "$PROBE_KIND" query-failed; has "exit status reported" "$PROBE_DETAIL" "exit 1"; has "sanitized SQL error reported" "$PROBE_DETAIL" 'unrecognized configuration parameter "rds.force_ssl"'
[ "$PROBE_KIND" != "$EMPTY_KIND" ] && ok "query failure and empty output are told apart" || bad "query failure and empty output are told apart"
run_bool 'on\n' 'psql: error: connection failed\n' 2; eq "non-zero exit wins even if stdout has a value" "$PROBE_KIND" query-failed
run_bool '' '\r\n  ERROR:  bad\x01thing\r\nsecond line\n' 3
eq "control characters and CR are stripped, first non-blank line only" "$PROBE_DETAIL" "exit 3: ERROR:  badthing"
LONG="$(printf 'E%.0s' $(seq 1 400))"; run_bool '' "$LONG\n" 1
[ "${#PROBE_DETAIL}" -le 160 ] && ok "long errors are truncated (${#PROBE_DETAIL} chars)" || bad "long errors are truncated (${#PROBE_DETAIL} chars)"
echo "--- not exposed / unexpected"
run_bool '<unset>\n';   eq "NULL setting is 'unset'" "$PROBE_KIND" unset
run_bool 'maybe\n';     eq "unknown spelling is 'unexpected'" "$PROBE_KIND" unexpected; eq "unexpected value reported exactly" "$PROBE_VALUE" maybe
run_bool 'we|rd\x02\n'; eq "odd characters in a value are neutralised" "$PROBE_KIND" unexpected; hasnt "no pipe or control char survives" "$PROBE_VALUE" "|"
echo "--- secrets never appear"
SEC="$(mktemp)"; printf 'S3cr3t-Value-123\n' > "$SEC"; PROBE_SECRET_FILES=("$SEC")
run_bool '' 'ERROR: password S3cr3t-Value-123 rejected\n' 1
eq "an error containing a secret is withheld" "$PROBE_DETAIL" "exit 1: (message withheld: it contains a secret)"; hasnt "the secret is not in the detail" "$PROBE_DETAIL" S3cr3t
run_bool 'S3cr3t-Value-123\n'; eq "a value containing a secret is withheld" "$PROBE_KIND" query-failed; hasnt "the secret is not in the detail" "$PROBE_DETAIL" S3cr3t
PROBE_SECRET_FILES=("$SEC" "/nonexistent/file")
run_bool '' 'ERROR: harmless\n' 1; has "a missing secret file is ignored" "$PROBE_DETAIL" "harmless"
rm -f "$SEC"; PROBE_SECRET_FILES=()
echo "--- generic value probe (log_statement and friends)"
FAKE_OUT='ddl\n'; FAKE_ERR=''; FAKE_RC=0; probe_setting log_statement fake; eq "plain value kind" "$PROBE_KIND" value; eq "plain value kept" "$PROBE_VALUE" ddl

echo "--- the runner's verdict for rds.force_ssl (the real function from runner-checks.sh, with fake pass/fail/info)"
SRC="$(awk '/^check_force_ssl_setting\(\) \{/{f=1} f{print} f&&/^\}/{exit}' "$HERE/../runner-checks.sh")"
[ -n "$SRC" ] && ok "found check_force_ssl_setting in runner-checks.sh" || bad "could not extract check_force_ssl_setting"
LOG=""
pass() { LOG+="PASS $*;"; }; fail() { LOG+="FAIL $*;"; }; info() { LOG+="INFO $*;"; }
probe_sql() { fake "$@"; }
eval "$SRC"
verdict() { LOG=""; FAKE_OUT="$1"; FAKE_ERR="${2-}"; FAKE_RC="${3:-0}"; check_force_ssl_setting; }
verdict 'on\n';                       has "enabled -> PASS naming the value" "$LOG" "PASS rds.force_ssl reads 'on' (enabled)"
verdict '1\n';                        has "'1' -> PASS naming the value" "$LOG" "PASS rds.force_ssl reads '1' (enabled)"
verdict 'off\n';                      has "disabled -> FAIL naming the value" "$LOG" "FAIL rds.force_ssl reads 'off' (DISABLED)"
verdict '';                           has "empty -> INCONCLUSIVE, says EMPTY output" "$LOG" "INFO INCONCLUSIVE rds.force_ssl: EMPTY output"; hasnt "empty is not a FAIL" "$LOG" "FAIL"
verdict '' 'ERROR:  boom\n' 1;        has "query failure -> INCONCLUSIVE, says QUERY FAILED with the sanitized error" "$LOG" "QUERY FAILED. exit 1: ERROR:  boom"; hasnt "query failure is not a FAIL line" "$LOG" "FAIL rds"
verdict '<unset>\n';                  has "unset -> INCONCLUSIVE, says NOT EXPOSED" "$LOG" "NOT EXPOSED to SQL"
verdict 'maybe\n';                    has "unexpected -> INCONCLUSIVE, names the value" "$LOG" "UNEXPECTED value 'maybe'"
echo "--- the separate live plaintext-refusal check exists and is independent of the setting probe"
grep -q '^check_plaintext_refused()' "$HERE/../runner-checks.sh" && ok "check_plaintext_refused is a separate function" || bad "check_plaintext_refused missing"
grep -c 'check_plaintext_refused ' "$HERE/../runner-checks.sh" | grep -qE '^[2-9]$' && ok "it is called from prep and from the tls stage (B2)" || bad "check_plaintext_refused is not called from both stages"

echo; echo "probe tests: $PASSES passed, $FAILS failed"
[ "$FAILS" -eq 0 ]
