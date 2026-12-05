#!/usr/bin/env bash
# LOCAL focused checks of the pg_stat_statements audit's COUNTER handling. No Docker, no AWS, no network: the query function is a canned stand-in,
# so these run anywhere. They pin the finding of the second hosted-demo live run (`INCONCLUSIVE (evicted)` with `evictions=?`): the old audit defaulted an
# unreadable (empty) eviction counter to 1 and reported it as an eviction. An unreadable counter is now its own verdict (no-counter) with fixed words.
# Run from Git Bash:  bash ops/rds-rehearsal/tests/test-pgss-counters.sh
set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
. "$HERE/../probe-lib.sh"
FAILS=0; PASSES=0
ok()  { PASSES=$((PASSES+1)); echo "PASS $*"; }
bad() { FAILS=$((FAILS+1)); echo "FAIL $*"; }
eq()  { if [ "$2" = "$3" ]; then ok "$1"; else bad "$1 (got '$2', expected '$3')"; fi; }
has() { case "$2" in *"$3"*) ok "$1";; *) bad "$1 (missing '$3' in '$2')";; esac; }

echo "=== counters: read, validated, and reported before and after (evictions=? was an UNREADABLE counter, not a read zero)"
# canned FN: a clean audit result except for the counters under test. S_D/S_R/S_E = dealloc, reset epoch, entries; "-" omits the row; "" prints it empty.
stub_row() { [ "$2" = "-" ] || printf '%s,%s\n' "$1" "$2"; }
stub() { cat >/dev/null; printf 'track_utility,off\n'; stub_row reset_epoch "$S_R"; stub_row dealloc "$S_D"; stub_row entries "${S_E:-5}"; printf 'usable,5\n'; }
S_E=5; S_R=1000; S_D=0
pgss_audit stub 2000 0 1000; eq "(stub) clean pass with a baseline" "$PGSS_VERDICT" ok
has "the pass reports before and after for evictions" "$PGSS_DETAIL" "evictions: before=0 after=0"
has "the pass reports before and after for the statistics reset time" "$PGSS_DETAIL" "stats_reset: before=1000 after=1000"
S_D=-; pgss_audit stub 2000 0 1000; eq "(stub) eviction counter row absent: no-counter, NOT evicted" "$PGSS_VERDICT" no-counter
has "absent counter named with the fixed word 'missing'" "$PGSS_DETAIL" "after=missing"
S_D=""; pgss_audit stub 2000 0 1000; eq "(stub) eviction counter empty: no-counter" "$PGSS_VERDICT" no-counter
S_D="12abc"; pgss_audit stub 2000 0 1000; eq "(stub) eviction counter malformed: no-counter" "$PGSS_VERDICT" no-counter
has "malformed is a fixed word, the raw value is not echoed" "$PGSS_DETAIL" "after=malformed"
case "$PGSS_DETAIL" in *12abc*) bad "the malformed raw value was echoed";; *) ok "the malformed raw value is not in the output";; esac
S_D=0; S_R=-; pgss_audit stub 2000 0 1000; eq "(stub) reset time absent: no-counter (it used to be skipped silently)" "$PGSS_VERDICT" no-counter
S_R=xyz; pgss_audit stub 2000 0 1000; eq "(stub) reset time malformed: no-counter" "$PGSS_VERDICT" no-counter
S_R=1000; S_E=-; pgss_audit stub 2000 0 1000; eq "(stub) entries count absent: no-counter (it used to pass)" "$PGSS_VERDICT" no-counter
S_E=5; pgss_audit stub 2000 missing 1000; eq "(stub) baseline eviction counter unreadable: no-counter" "$PGSS_VERDICT" no-counter
pgss_audit stub 2000 0 malformed; eq "(stub) baseline reset time malformed: no-counter" "$PGSS_VERDICT" no-counter
S_D=3; pgss_audit stub 2000 1 1000; eq "(stub) counter grew 1 -> 3: evicted" "$PGSS_VERDICT" evicted
has "evicted reports both counters" "$PGSS_DETAIL" "evictions: before=1 after=3"
S_D=0; pgss_audit stub 2000 2 1000; eq "(stub) counter went backwards: reset, never a pass" "$PGSS_VERDICT" reset
S_D=2; pgss_audit stub 2000 2 1000; eq "(stub) same nonzero counter before and after: no NEW eviction: ok" "$PGSS_VERDICT" ok
S_R=2500; pgss_audit stub 2000 2 1000; eq "(stub) reset time moved after the start: reset" "$PGSS_VERDICT" reset
S_R=800; pgss_audit stub 2000 2 700; eq "(stub) reset time differs from the baseline: reset" "$PGSS_VERDICT" reset
S_R=none; S_D=0; pgss_audit stub 2000 0 none; eq "(stub) never reset (none before and after): ok" "$PGSS_VERDICT" ok
S_R=1000; pgss_audit stub 2000; eq "(stub) no baseline, counter 0: still ok (rehearsal runner path unchanged)" "$PGSS_VERDICT" ok
S_D=1; pgss_audit stub 2000; eq "(stub) no baseline, counter above 0: evicted (fail-closed fallback)" "$PGSS_VERDICT" evicted
has "the fallback says no baseline was taken" "$PGSS_DETAIL" "before=not-taken"
sql_err_fn() { cat >/dev/null; printf 'ERROR:  relation "pg_stat_statements_info" does not exist\nLINE 1: select dealloc from pg_stat_statements_info\n' >&2; return 3; }
pgss_audit sql_err_fn 2000 0 1000; eq "(stub) an SQL error is query-failed" "$PGSS_VERDICT" query-failed
case "$PGSS_DETAIL" in *"LINE 1"*|*"select dealloc"*) bad "statement text reached the detail";; *) ok "only the ERROR line is kept; no statement text";; esac
pgss_snapshot sql_err_fn; eq "(stub) a failing baseline query is query-failed with both counters 'missing'" "$PGSS_SNAP_VERDICT/$PGSS_SNAP_DEALLOC/$PGSS_SNAP_RESET" "query-failed/missing/missing"
secret_fn() { cat >/dev/null; printf 'ERROR:  invalid input %s
LINE 1: CREATE ROLE x PASSWORD y
' "SYNTH-secret-0123456789abcdef" >&2; return 3; }
SF="$(mktemp)"; printf '%s
' "SYNTH-secret-0123456789abcdef" > "$SF"
PROBE_SECRET_FILES=("$SF"); pgss_audit secret_fn 2000 0 1000
eq "(stub) a secret in the FIRST error line: query-failed" "$PGSS_VERDICT" query-failed
case "$PGSS_DETAIL" in *SYNTH-secret*) bad "the secret reached the detail";; *) ok "the secret is not in the detail (line withheld)";; esac
has "the withheld line is said to be withheld" "$PGSS_DETAIL" "message withheld"
PROBE_SECRET_FILES=(); pgss_audit secret_fn 2000 0 1000
case "$PGSS_DETAIL" in *SYNTH-secret*) ok "(control) with no secret files registered the line WOULD pass through: the hosted stage must register them";; *) bad "control: expected the unregistered secret to show";; esac
rm -f "$SF"

echo; echo "pg_stat_statements counter tests: $PASSES passed, $FAILS failed"
[ "$FAILS" -eq 0 ]
