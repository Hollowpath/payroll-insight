#!/usr/bin/env bash
# LOCAL focused checks (disposable PostgreSQL 16 in Docker; no AWS, nothing leaves this machine) for the pg_stat_statements finding of the
# second RDS rehearsal: one migration-password match in pg_stat_statements, none in the RDS log or container output.
#   1. reproduce it with a SYNTHETIC canary and identify the source by counts and statement type, never by statement text;
#   2. test whether pg_stat_statements.track_utility=off set before any password-bearing SQL prevents it (session-level and server-level);
#   3. test that the bootstrap guard REFUSES, before any password is sent, when the protection cannot be verified;
#   4. test that the audit never accepts a zero count after a statistics reset, with tracking on, after eviction, or with unreadable secrets.
# Run from Git Bash:  bash ops/rds-rehearsal/tests/test-pgss-utility.sh        (image: PG_IMAGE, default postgres:16-alpine; must exist locally)
set -u
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
. "$HERE/../probe-lib.sh"
PG_IMAGE="${PG_IMAGE:-postgres:16-alpine}"
FAILS=0; PASSES=0
ok()  { PASSES=$((PASSES+1)); echo "PASS $*"; }
bad() { FAILS=$((FAILS+1)); echo "FAIL $*"; }
eq()  { if [ "$2" = "$3" ]; then ok "$1"; else bad "$1 (got '$2', expected '$3')"; fi; }
has() { case "$2" in *"$3"*) ok "$1";; *) bad "$1 (missing '$3' in '$2')";; esac; }

command -v docker >/dev/null 2>&1 && docker image inspect "$PG_IMAGE" >/dev/null 2>&1 || { echo "SKIP: Docker or image $PG_IMAGE is not available locally (no pull is attempted)"; exit 0; }

RUNTAG="hrp-pgss-$$"; CTS=()
cleanup() { for c in "${CTS[@]:-}"; do [ -n "$c" ] && docker rm -f "$c" >/dev/null 2>&1; done; }
trap cleanup EXIT

# synthetic secrets: random, used nowhere else, never printed
declare -A SECRET
for n in app_pw maint_pw mig_pw master_pw canary; do SECRET[$n]="SYNTH-$n-$(od -An -N12 -tx1 /dev/urandom | tr -d ' \n')"; done

start_pg() { # name [postgres -c options...] -> sets CT, waits until the final server (with pg_stat_statements preloaded) answers
  CT="$RUNTAG-$1"; shift; CTS+=("$CT")
  docker run -d --name "$CT" -e POSTGRES_PASSWORD=synthetic-not-a-secret "$PG_IMAGE" -c shared_preload_libraries="$([ -n "${NOPRELOAD:-}" ] || echo pg_stat_statements)" "$@" >/dev/null || return 1
  local i
  for i in $(seq 1 60); do   # the final server (the one started with the -c options) is the one that answers on TCP / shows the preload
    docker exec "$CT" pg_isready -h 127.0.0.1 -q || { sleep 1; continue; }; if [ -n "${NOPRELOAD:-}" ]; then break
    else [ "$(docker exec "$CT" psql -U postgres -d postgres -Atqc "show shared_preload_libraries" 2>/dev/null)" = pg_stat_statements ] && break; fi; sleep 1
  done
  [ -n "${NO_EXT:-}" ] || docker exec "$CT" psql -U postgres -d postgres -qc "CREATE EXTENSION pg_stat_statements" || return 1
  docker exec -u root "$CT" mkdir -p /sec
  local n; for n in "${!SECRET[@]}"; do printf '%s\n' "${SECRET[$n]}" | docker exec -i -u root "$CT" sh -c "cat > /sec/$n && chmod 644 /sec/$n"; done
  docker exec "$CT" psql -U postgres -d postgres -qc "CREATE ROLE lowpriv LOGIN CREATEROLE" || return 1
  sleep 1
}
ctr_psql() { docker exec -i "$CT" psql -U postgres -d postgres "$@"; }   # the FN for pgss_audit (the master)
now_in_ct() { docker exec "$CT" date +%s; }

# The password-bearing SQL, one statement shape per secret (the first is step 0's shape; the DO block is the provisioning shape).
pw_sql() {
  cat <<'SQL'
\set pw `cat /sec/mig_pw`
CREATE ROLE tmig LOGIN NOSUPERUSER CREATEROLE PASSWORD :'pw';
\set pw `cat /sec/app_pw`
ALTER ROLE tmig PASSWORD :'pw';
\set pw `cat /sec/maint_pw`
SELECT set_config('app.pw', :'pw', false);
DO $$ BEGIN EXECUTE format('CREATE ROLE tmaint LOGIN PASSWORD %L', current_setting('app.pw')); END $$;
\set cv `cat /sec/canary`
CREATE ROLE canary_probe LOGIN PASSWORD :'cv';
DROP ROLE canary_probe;
SELECT 1;
SQL
}
step0_only_sql() { printf '%s\n' '\set pw `cat /sec/mig_pw`' "CREATE ROLE tmig2 LOGIN NOSUPERUSER CREATEROLE PASSWORD :'pw';"; }
run_sql() { # user guard(0|1) sqlfunction -> psql exit status; output (counts, never secrets) in RUN_OUT
  RUN_OUT="$({ [ "$2" = 1 ] && pgss_guard_sql; "$3"; } | docker exec -i "$CT" psql -U "$1" -d postgres -v ON_ERROR_STOP=1 -q -f - 2>&1)"; return "${PIPESTATUS[1]:-$?}"
}
no_secret_text() { local n bad=0; for n in "${!SECRET[@]}"; do case "$1" in *"${SECRET[$n]}"*) bad=1;; esac; done; [ "$bad" = 0 ]; }

echo "=== 1. reproduce: track_utility at its default (on), no guard"
start_pg A || { bad "could not start the disposable PostgreSQL"; exit 1; }
eq "server is PostgreSQL 16" "$(ctr_psql -Atqc "select substring(current_setting('server_version') from '^[0-9]+')")" 16
eq "track_utility defaults to on" "$(ctr_psql -Atqc "show pg_stat_statements.track_utility")" on
SINCE_A="$(now_in_ct)"
run_sql postgres 0 pw_sql; eq "password SQL ran" "$?" 0
pgss_audit ctr_psql "$SINCE_A"
eq "the match is reproduced" "$PGSS_VERDICT" leak
has "source by count and statement type: the migration password (step 0's CREATE ROLE ... PASSWORD)" "$PGSS_DETAIL" "migrator: CREATE ROLE/USER x1"
has "a top-level ALTER ROLE ... PASSWORD matches the same way" "$PGSS_DETAIL" "app: ALTER ROLE/USER x1"
has "the throwaway canary matches as well" "$PGSS_DETAIL" "canary: CREATE ROLE/USER x1"
case "$PGSS_DETAIL" in *maint:*) bad "the DO/EXECUTE format and set_config provisioning shape must NOT match";; *) ok "provisioning shape (set_config SELECT plus DO block) does not match: it is normalised or nested";; esac
no_secret_text "$PGSS_DETAIL" && ok "the audit detail contains no secret and no statement text" || bad "the audit detail leaked a secret"
case "$PGSS_DETAIL" in *PASSWORD*|*password*) bad "audit detail contains statement text";; *) ok "no statement text in the audit detail";; esac

echo "=== 2. session-level protection: track_utility=off before any password-bearing SQL (server default still on)"
start_pg B
SINCE_B="$(now_in_ct)"
run_sql postgres 1 pw_sql; eq "guard passes for a superuser and the password SQL runs" "$?" 0
pgss_audit ctr_psql "$SINCE_B"
has "no password text matched in pg_stat_statements" "$PGSS_DETAIL" "track_utility=on"
case "$PGSS_DETAIL" in *"matches ("*) bad "session-level off did not prevent the match: $PGSS_DETAIL";; *) ok "session-level off PREVENTS every match (step 0 shape, ALTER shape, canary)";; esac
eq "but a fresh session still reads on, so the audit refuses to call it a pass" "$PGSS_VERDICT" not-off
eq "the control statements are still tracked (zero is not vacuous)" "$(ctr_psql -Atqc "select count(*) > 0 from pg_stat_statements where query like 'SELECT \$1%'")" t

echo "=== 3. the guard refuses when the protection cannot be verified"
run_sql lowpriv 1 step0_only_sql; RC=$?
[ "$RC" -ne 0 ] && ok "refused with exit $RC (non-superuser, server value on, cannot set it)" || bad "the guard did not refuse"
has "the refusal is explained" "$RUN_OUT" "REFUSED: pg_stat_statements.track_utility is not off"
eq "no password-bearing statement ran: the role was not created" "$(ctr_psql -Atqc "select count(*) from pg_roles where rolname='tmig2'")" 0
no_secret_text "$RUN_OUT" && ok "the refusal output holds no secret" || bad "refusal output leaked a secret"
pgss_audit ctr_psql "$SINCE_B"
case "$PGSS_DETAIL" in *"migrator:"*) bad "the refused session still left a migration-password entry";; *) ok "and no migration-password entry exists for the refused attempt";; esac
ctr_psql -qc "SET pg_stat_statements.track_utility = off" >/dev/null 2>&1 && ok "(control) a superuser may set it, so the refusal above is the privilege check, not a typo" || bad "control"

echo "=== 4. server-level off (the parameter-group value): a non-superuser that cannot SET it still passes the guard"
start_pg C -c pg_stat_statements.track_utility=off
SINCE_C="$(now_in_ct)"
run_sql lowpriv 1 pw_sql; eq "guard passes on the server-side value and the password SQL runs" "$?" 0
pgss_audit ctr_psql "$SINCE_C"
eq "no match, track_utility off, no reset, no eviction: ok" "$PGSS_VERDICT" ok
has "the audit reports its evidence" "$PGSS_DETAIL" "track_utility=off"

echo "=== 5. a statistics reset must never establish a pass"
sleep 1; ctr_psql -qc "select pg_stat_statements_reset()" >/dev/null
ctr_psql -qc "select 1" >/dev/null
pgss_audit ctr_psql "$SINCE_C"
eq "after a reset the zero counts are rejected" "$PGSS_VERDICT" reset
pgss_audit ctr_psql ""
eq "without a start time the audit cannot rule out a reset" "$PGSS_VERDICT" reset

echo "=== 6. other inconclusive states"
mv_secret() { docker exec -u root "$CT" mv "/sec/$1" "/sec/$2"; }
mv_secret mig_pw mig_pw.off; pgss_audit ctr_psql "$(now_in_ct)"; eq "an unreadable secret is refused (it would match every statement)" "$PGSS_VERDICT" no-secrets; mv_secret mig_pw.off mig_pw
fail_fn() { echo "ERROR: boom ${SECRET[mig_pw]}" >&2; return 2; }
PROBE_SECRET_FILES=(); tmp="$(mktemp)"; printf '%s\n' "${SECRET[mig_pw]}" > "$tmp"; PROBE_SECRET_FILES=("$tmp")
pgss_audit fail_fn 1; eq "a failing query is reported as query-failed" "$PGSS_VERDICT" query-failed
no_secret_text "$PGSS_DETAIL" && ok "and a secret inside the error text is withheld" || bad "secret in error text"
rm -f "$tmp"; PROBE_SECRET_FILES=()
start_pg E -c pg_stat_statements.track_utility=off -c pg_stat_statements.max=100
SINCE_E="$(now_in_ct)"
for i in $(seq 1 150); do echo "select $(seq -s, 1 "$i");"; done | docker exec -i "$CT" psql -U postgres -d postgres -q -f - >/dev/null
pgss_audit ctr_psql "$SINCE_E"; eq "evicted entries are refused (a match could have been dropped)" "$PGSS_VERDICT" evicted

echo "=== 6b. real PostgreSQL: counters before and after (the canned-output cases are in test-pgss-counters.sh)"
start_pg F -c pg_stat_statements.track_utility=off -c pg_stat_statements.max=100
SINCE_F="$(now_in_ct)"; pgss_snapshot ctr_psql
eq "(real) baseline read from PostgreSQL: valid numbers" "$PGSS_SNAP_VERDICT" ok
[[ "$PGSS_SNAP_DEALLOC" =~ ^[0-9]+$ && "$PGSS_SNAP_RESET" =~ ^[0-9]+$ ]] && ok "baseline evictions=$PGSS_SNAP_DEALLOC and reset epoch=$PGSS_SNAP_RESET are validated integers" || bad "baseline not numeric: '$PGSS_SNAP_DEALLOC' '$PGSS_SNAP_RESET'"
BD="$PGSS_SNAP_DEALLOC"; BR="$PGSS_SNAP_RESET"
for i in $(seq 1 150); do echo "select $(seq -s, 1 "$i");"; done | docker exec -i "$CT" psql -U postgres -d postgres -q -f - >/dev/null
pgss_audit ctr_psql "$SINCE_F" "$BD" "$BR"; eq "(real) genuine eviction against the baseline" "$PGSS_VERDICT" evicted
[[ "$PGSS_DETAIL" =~ evictions:\ before=0\ after=[1-9][0-9]* ]] && ok "the detail shows before=0 and a positive after" || bad "eviction detail: $PGSS_DETAIL"
sleep 1; ctr_psql -qc "select pg_stat_statements_reset()" >/dev/null; ctr_psql -qc "select 1" >/dev/null
pgss_audit ctr_psql "$SINCE_F" "$BD" "$BR"; eq "(real) a statistics reset after the baseline" "$PGSS_VERDICT" reset
[[ "$PGSS_DETAIL" =~ stats_reset:\ before=$BR\ after=[0-9]+ ]] && ok "the detail shows the before and after reset timestamps" || bad "reset detail: $PGSS_DETAIL"
start_pg G -c pg_stat_statements.track_utility=off
SINCE_G="$(now_in_ct)"; pgss_snapshot ctr_psql; run_sql lowpriv 1 pw_sql; eq "password SQL ran" "$?" 0
pgss_audit ctr_psql "$SINCE_G" "$PGSS_SNAP_DEALLOC" "$PGSS_SNAP_RESET"; eq "(real) clean pass with a baseline" "$PGSS_VERDICT" ok
has "the clean pass reports before=0 after=0" "$PGSS_DETAIL" "evictions: before=0 after=0"
no_secret_text "$PGSS_DETAIL" && ok "no secret in the clean detail" || bad "secret in the clean detail"

echo "=== 6c. the audit views start ABSENT: guarded setup succeeds, or stops before any password-bearing SQL"
NO_EXT=1 start_pg H -c pg_stat_statements.track_utility=off
eq "(control) the extension is absent: the info view does not exist" "$(ctr_psql -Atqc "select to_regclass('pg_stat_statements_info') is null")" t
pgss_audit ctr_psql "$(now_in_ct)" 0 1; eq "the audit stays fail-closed with the views absent: query-failed" "$PGSS_VERDICT" query-failed
has "and says which relation is missing (first error line only)" "$PGSS_DETAIL" "does not exist"
case "$PGSS_DETAIL" in *"LINE "*|*"select "*) bad "statement text in the detail";; *) ok "no statement text in the error detail";; esac
pgss_snapshot ctr_psql; eq "the baseline read is refused too (query-failed, counters missing)" "$PGSS_SNAP_VERDICT/$PGSS_SNAP_DEALLOC/$PGSS_SNAP_RESET" "query-failed/missing/missing"
pgss_ensure_views ctr_psql; eq "setup as the master creates the extension and reads both views" "$PGSS_SETUP_VERDICT" ready
eq "the view now exists" "$(ctr_psql -Atqc "select to_regclass('pg_stat_statements_info') is not null")" t
pgss_ensure_views ctr_psql; eq "setup is idempotent" "$PGSS_SETUP_VERDICT" ready
SINCE_H="$(now_in_ct)"; pgss_snapshot ctr_psql; eq "baseline readable after setup" "$PGSS_SNAP_VERDICT" ok
run_sql postgres 1 pw_sql; eq "password SQL runs only after the setup passed" "$?" 0
pgss_audit ctr_psql "$SINCE_H" "$PGSS_SNAP_DEALLOC" "$PGSS_SNAP_RESET"; eq "and the audit then passes" "$PGSS_VERDICT" ok
# stop cases: the caller sends password SQL only when setup returned ready
guarded_pw() { pgss_ensure_views "$1"; [ "$PGSS_SETUP_VERDICT" = ready ] || return 9; run_sql postgres 1 pw_sql; }
NO_EXT=1 start_pg I -c pg_stat_statements.track_utility=off; ctr_psql_low() { docker exec -i "$CT" psql -U lowpriv -d postgres "$@"; }
guarded_pw ctr_psql_low; eq "an unprivileged role cannot create the extension: stopped before password SQL" "$?" 9
eq "setup verdict is setup-failed" "$PGSS_SETUP_VERDICT" setup-failed
has "with the permission error as its first line" "$PGSS_SETUP_DETAIL" "permission denied"
eq "no password-bearing statement ran: the role was not created" "$(ctr_psql -Atqc "select count(*) from pg_roles where rolname='tmig'")" 0
NOPRELOAD=1 NO_EXT=1 start_pg J
guarded_pw ctr_psql; eq "library not preloaded: the view cannot be read, stopped before password SQL" "$?" 9
eq "setup verdict is setup-failed" "$PGSS_SETUP_VERDICT" setup-failed
has "the first error line names the preload requirement" "$PGSS_SETUP_DETAIL" "shared_preload_libraries"
eq "no password-bearing statement ran: the role was not created" "$(ctr_psql -Atqc "select count(*) from pg_roles where rolname='tmig'")" 0
unreadable_fn() { cat >/dev/null; printf 'pgss,3\n'; return 0; }
pgss_ensure_views unreadable_fn; eq "(stub) the info view row missing: unreadable, not ready" "$PGSS_SETUP_VERDICT" unreadable
has "named with a fixed word" "$PGSS_SETUP_DETAIL" "pg_stat_statements_info=missing"
PROBE_SECRET_FILES=(); tmp="$(mktemp)"; printf '%s\n' "${SECRET[mig_pw]}" > "$tmp"; PROBE_SECRET_FILES=("$tmp")
pgss_ensure_views fail_fn; no_secret_text "$PGSS_SETUP_DETAIL" && ok "a secret in the first error line is withheld from the setup detail" || bad "secret in setup detail"
rm -f "$tmp"; PROBE_SECRET_FILES=()

echo "=== 7. wiring in the rehearsal scripts"
R="$HERE/../runner-checks.sh"; C="$HERE/../10-create.sh"
g="$(awk '/pgss_guard_sql/{print NR; exit}' "$R")"; s="$(awk '/CREATE ROLE :"mig"/{print NR; exit}' "$R")"
[ -n "$g" ] && [ -n "$s" ] && [ "$g" -lt "$s" ] && ok "step 0 puts the guard before the migration password statement (line $g < $s)" || bad "step 0 does not apply the guard before the password"
awk '/^stage_step0\(\)/{f=1} f&&/pgss_guard_sql/{h=1} f&&/^}/{exit} END{exit !h}' "$R" && ok "the guard is inside stage_step0" || bad "guard not in stage_step0"
grep -q 'pg_stat_statements.track_utility,ParameterValue=0' "$C" && ok "10-create.sh sets track_utility=0 (off) in the parameter group before any password" || bad "parameter group does not set track_utility=off"
awk '/^stage_setup\(\)/{f=1} f&&/track_utility/{h=1} f&&/CREATE ROLE canary_probe/{exit} END{exit !h}' "$R" && ok "stage_setup refuses unless track_utility is off BEFORE the canary and migrate password SQL" || bad "stage_setup has no track_utility refusal before password SQL"
grep -q 'pgss_audit' "$R" && ok "the logs stage uses the audit (counts, types, no reset, no eviction)" || bad "logs stage does not use pgss_audit"
if grep -rn 'pg_stat_statements_reset' "$HERE/.." --include='*.sh' | grep -v '/tests/' | grep -q .; then bad "a rehearsal script calls pg_stat_statements_reset"; else ok "no rehearsal script resets the statistics"; fi
grep -q 'CREATE ROLE canary_probe' "$R" && grep -q 'positive control: the RDS log contains the canary' "$R" && ok "the RDS log canary positive control is preserved as a separate check" || bad "RDS log canary positive control missing"

echo; echo "pg_stat_statements tests: $PASSES passed, $FAILS failed"
[ "$FAILS" -eq 0 ]
