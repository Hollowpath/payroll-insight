#!/usr/bin/env bash
# LOCAL focused check of the hosted demo's PROVISION stage (no AWS, nothing leaves this machine). It runs the REAL stage_provision() and its real helpers from
# host-stages.sh, and the real probe-lib.sh (gates, pgss_guard_sql, pgss_audit), against a disposable PostgreSQL 16 with pg_stat_statements in Docker (image
# PG_IMAGE, default postgres:16-alpine, must exist locally; nothing is pulled). Only the edges are stand-ins: `dpsql` runs psql inside that container (as the
# user named in the env file), `dc` stands in for the migrate / provision-maintenance / operator / cleanup containers (it makes the same roles with the same
# password-bearing SQL shape), and `aws` serves a synthetic Cognito env. All secrets are synthetic, random, and checked to be absent from every output.
# HOST_STAGES=<file> runs another copy of host-stages.sh (used to reproduce the first live run's failures against the code as it was).
# Run from Git Bash:  bash ops/hosted-demo/tests/test-provision-local.sh
set -u
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"; OPS="$HERE/.."; REH="$OPS/../rds-rehearsal"
HS="${HOST_STAGES:-$OPS/host-stages.sh}"; PG_IMAGE="${PG_IMAGE:-postgres:16-alpine}"
FAILS=0; PASSES=0
ok()  { PASSES=$((PASSES+1)); echo "PASS $*"; }
bad() { FAILS=$((FAILS+1)); echo "FAIL $*"; }
yes_() { if ( eval "$2" ); then ok "$1"; else bad "$1"; fi; }
command -v docker >/dev/null 2>&1 && docker image inspect "$PG_IMAGE" >/dev/null 2>&1 || { echo "SKIP: Docker or image $PG_IMAGE is not available locally (no pull is attempted)"; exit 0; }
W="$(mktemp -d)"; CTS=(); cleanup() { for c in "${CTS[@]:-}"; do [ -n "$c" ] && docker rm -f "$c" >/dev/null 2>&1; done; rm -rf "$W"; }; trap cleanup EXIT
wp() { command -v cygpath >/dev/null 2>&1 && cygpath -m "$1" || printf '%s' "$1"; }

start_pg() { # name [extra postgres -c options]  -> CT
  CT="hrp-prov-$$-$1"; shift; CTS+=("$CT")
  docker run -d --name "$CT" -e POSTGRES_PASSWORD=synthetic-not-a-secret "$PG_IMAGE" -c shared_preload_libraries="$([ -n "${NOPRELOAD:-}" ] || echo pg_stat_statements)" -c pg_stat_statements.track_utility="${TRACK:-off}" \
    -c log_statement=none -c log_min_error_statement=panic "$@" >/dev/null || return 1
  local i; for i in $(seq 1 60); do
    docker exec "$CT" pg_isready -h 127.0.0.1 -q || { sleep 1; continue; }; if [ -n "${NOPRELOAD:-}" ]; then break
    else [ "$(docker exec "$CT" psql -U postgres -d postgres -Atqc "show shared_preload_libraries" 2>/dev/null)" = pg_stat_statements ] && break; fi; sleep 1; done
  [ -n "${NO_EXT:-}" ] || docker exec "$CT" psql -U postgres -d postgres -qc "CREATE EXTENSION pg_stat_statements" >/dev/null || return 1   # NO_EXT: start with the audit views ABSENT
  docker exec -u root "$CT" mkdir -p /sec && sleep 1
}

# one stage run: fresh container, fresh /run/hrp-like tree, the real functions evaluated from $HS
run_case() { # label  [ENV=value ...]  -> OUT (stdout+stderr), REPORT (report-provision.txt), HD (the /run/hrp stand-in), SEEN (every secret value the harness saw)
  local label="$1"; shift; local c="$W/$label"; mkdir -p "$c/H/sec" "$c/H/out" "$c/E"
  start_pg "$label" ${PGOPTS:-} || { echo "container did not start"; return 1; }
  HD="$c/H"; : > "$c/seen"; SEEN="$c/seen"
  # prep's leftovers and the file every stage downloads: these exist in /run/hrp when provision starts, exactly as on the host
  printf 'REGION=ap-southeast-1\nDB_ID=hrp-demo-x\nDB_HOST=db.synthetic.invalid\nBUCKET=b\nDEMO_HOST=hr-demo.test\nDEADLINE_EPOCH=%s\n' "$(( $(date +%s) + 7200 ))" > "$HD/run.env"
  echo "10.0.0.5" > "$HD/db_ip"; echo "PASS earlier prep line" > "$HD/report-prep.txt"; echo "curl: synthetic prep error text" > "$HD/out/prep-psql.err"
  printf 'PGHOST=db.synthetic.invalid\nPGUSER=postgres\nPGDATABASE=postgres\nPGSSLMODE=verify-full\n' > "$HD/master.env"; echo "SYNTH-master-$(openssl rand -hex 12)" > "$HD/sec/master_pw"
  cat "$HD/sec/master_pw" >> "$SEEN"
  local fn; fn="$c/fns.sh"
  { awk '/^MIGIMG=/{f=1} /^install_cert\(\)/{f=0} f' "$HS"; awk '/^stage_provision\(\) \{/{f=1} f{print} f&&/^}/{exit}' "$HS"; } > "$fn"
  grep -q '^stage_provision()' "$fn" || { echo "could not extract stage_provision from $HS"; return 1; }
  (
    export CT W; H="$HD"; E="$c/E"; OPT="$c/opt"; DOCS="$c/docs"; BUCKET=b; REGION=ap-southeast-1; DB_HOST=db.synthetic.invalid; DEMO_HOST=hr-demo.test; STAGE=provision; CADIR="$c/ca"
    . "${PROBE_LIB:-$REH/probe-lib.sh}"; . "$fn"
    DEADLINE_EPOCH="$(sed -n 's/^DEADLINE_EPOCH=//p' "$HD/run.env")"   # the real host script sources run.env at its top
    for kv in "$@"; do export "$kv"; done
    # ---- stand-ins for the edges only ----
    dpsql() { local ef="$1"; shift; local u d; u="$(sed -n 's/^PGUSER=//p' "$ef")"; d="$(sed -n 's/^PGDATABASE=//p' "$ef")"
      [ "${TEST_DROP_CANARY:-}" = yes ] && [ "$*" = "-Atq -F, -f -" ] && rm -f "$H/sec/canary"
      docker exec -u root "$CT" sh -c 'rm -rf /sec/*' >/dev/null 2>&1; docker cp "$(wp "$H/sec")/." "$CT:/sec" >/dev/null 2>&1
      cat "$H/sec/"* >> "$SEEN" 2>/dev/null
      if [ -n "${TEST_AUDIT_MODE:-}" ] && [ "$*" = "-Atq -F, -f -" ]; then   # call 1 = view setup, call 2 = the baseline snapshot, call 3 = the audit
        local n=$(( $(cat "$W/calls-$CT" 2>/dev/null || echo 0) + 1 )); echo "$n" > "$W/calls-$CT"
        case "$TEST_AUDIT_MODE:$n" in
          basefail:2) cat >/dev/null; echo "ERROR:  synthetic baseline failure" >&2; return 3;;
          sqlerr:3) cat >/dev/null; printf 'ERROR:  invalid input %s
LINE 1: CREATE ROLE canary_probe LOGIN PASSWORD '"'"'x'"'"'
' "$(cat "$H/sec/mig_pw")" >&2; return 3;;
          nocounter:3) docker exec -i -e PGDATABASE="$d" "$CT" psql -U "$u" "$@" | grep -v '^dealloc,'; return 0;;
          evict:3) for i in $(seq 1 150); do echo "select $(seq -s, 1 "$i");"; done | docker exec -i "$CT" psql -U postgres -d postgres -q -f - >/dev/null;;
          reset:3) docker exec "$CT" psql -U postgres -d postgres -qc "select pg_stat_statements_reset()" >/dev/null;;
        esac
      fi
      docker exec -i -e PGDATABASE="$d" "$CT" psql -U "$u" "$@"; }
    dc() { local ef="" svc="" a; while [ $# -gt 0 ]; do case "$1" in --env-file) ef="$2"; shift;; run|--rm|--profile) [ "$1" = --profile ] && shift;; *) svc="$1";; esac; shift; done
      local v; v() { sed -n "s/^$1=//p" "$ef" | tail -1; }; local mu; mu="$(v HOSTED_MIGRATION_USER)"
      case "$svc" in
        migrate) docker exec -i -e PGDATABASE=hrpayroll "$CT" psql -U "$mu" -v ON_ERROR_STOP=1 -q -v ap="$(v APP_DB_PASSWORD)" >/dev/null <<'SQL'
CREATE TABLE flyway_schema_history (version text, success boolean);
INSERT INTO flyway_schema_history SELECT g::text, true FROM generate_series(1, 18) g;
CREATE ROLE hrpayroll_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD :'ap';
SQL
          # a rehearsal run's database also has the application's REAL V22 migration (the marker table; SELECT only for the runtime role)
          if [ "${REHEARSAL:-}" = yes ]; then docker exec -i -e PGDATABASE=hrpayroll "$CT" psql -U "$mu" -v ON_ERROR_STOP=1 -q < "$OPS/../../backend/src/main/resources/db/migration/V22__rehearsal_marker.sql" >/dev/null; fi
          echo "migrate: done"; if [ "${STUB_LEAK:-}" = mig ]; then echo "debug: $(v HOSTED_MIGRATION_PASSWORD)"; fi;;
        provision-maintenance) docker exec -i -e PGDATABASE=hrpayroll "$CT" psql -U "$mu" -v ON_ERROR_STOP=1 -q -v mp="$(v MAINT_DB_PASSWORD)" >/dev/null <<'SQL'
CREATE ROLE hrpayroll_maint LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD :'mp';
SQL
          echo "provision-maintenance: done";;
        operator) if [ -e "$W/op-$CT" ]; then echo "command=provision-admin result=NO_CHANGE"; else : > "$W/op-$CT"; echo "command=provision-admin result=CREATED"; fi;;
        cleanup) echo "cleanup: rows=0 complete=true";;
      esac; }
    aws() { case "$*" in *"secrets/cognito.env"*) local dest="$4"; printf 'COGNITO_ISSUER=https://cognito-idp.ap-southeast-1.amazonaws.com/ap-southeast-1_SYNTH\nCOGNITO_CLIENT_ID=synthclient\nCOGNITO_CLIENT_SECRET=SYNTH-client-%s\nCOGNITO_DOMAIN_HOST=synth.auth.ap-southeast-1.amazoncognito.com\nADMIN_SUB=00000000-0000-0000-0000-000000000001\n' "$(openssl rand -hex 12)" > "$dest"; sed -n 's/^COGNITO_CLIENT_SECRET=//p' "$dest" >> "$SEEN";; esac; return 0; }
    stat() { echo 600; }    # Windows file modes are not Unix modes; the mode check is not what this suite tests
    cat "$H/sec/"* >/dev/null 2>&1
    stage_provision; echo "STAGE-RETURNED"; echo "FAILED-FLAG=$FAILED"
  ) > "$c/out.txt" 2>&1
  OUT="$(cat "$c/out.txt")"; REPORT="$(cat "$HD/report-provision.txt" 2>/dev/null)"
  docker rm -f "$CT" >/dev/null 2>&1
  [ -n "${SHOW_REPORT:-}" ] && printf '%s
' "$REPORT" | grep -E "^(FAIL|INFO)" | cut -c1-220
}
leaks() { # nothing the harness saw as a secret value may appear in the output or the report (the harness records values as they reach the container)
  local v n=0; while read -r v; do [ ${#v} -ge 16 ] && { printf '%s\n%s\n' "$OUT" "$REPORT" | grep -qF -- "$v" && n=$((n+1)); }; done < <(sort -u "$SEEN"); echo "$n"; }
statement_text() { printf '%s\n%s\n' "$OUT" "$REPORT" | grep -ciE "create role|password '|alter role|\\\\set |canary_probe" ; }

echo "=== 1. healthy provisioning (real stage code, real PostgreSQL 16 + pg_stat_statements)"
run_case ok
yes_ "no FAIL line; the stage ran to its end" '! printf "%s\n" "$REPORT" | grep -q "^FAIL" && printf "%s" "$OUT" | grep -q "STAGE-RETURNED"'
yes_ "step 0, canary, migrate, roles, operator (CREATED then NO_CHANGE) and cleanup all PASS" 'for k in "step 0:" "canary statement sent" "migrate:" "runtime and maintenance roles" "operator provision-admin:" "operator provision-admin repeat:" "cleanup as hrpayroll_maint"; do printf "%s\n" "$REPORT" | grep -q "^PASS $k" || exit 1; done'
yes_ "the password scan reads FIVE of five probe values and finds none in pg_stat_statements (verdict ok)" 'printf "%s\n" "$REPORT" | grep -q "^PASS pg_stat_statements holds no migration, runtime, maintenance or master password (track_utility=off" && ! printf "%s\n" "$REPORT" | grep -q "of 5 secrets"'
yes_ "container-output scan covers master, migration, runtime, maintenance and canary (count 0 each)" 'for k in master_pw mig_pw app_pw maint_pw canary; do printf "%s\n" "$REPORT" | grep -q "^PASS container output: no occurrence of $k (count 0)" || exit 1; done'
yes_ "retention passes: nothing left in /run/hrp (including run.env, db_ip, step0.epoch, prep's error text)" 'printf "%s\n" "$REPORT" | grep -q "^PASS password retention: no secret file remains" && [ ! -e "$HD/run.env" ] && [ -z "$(find "$HD" -type f ! -name "report-*.txt")" ]'
yes_ "only report files remain at the top level of /run/hrp" '[ "$(find "$HD" -maxdepth 1 -type f | sed "s|.*/||" | grep -vc "^report-")" = 0 ]'
yes_ "the stack environment and the cleanup environment exist; no migration password variable is in them" '[ -s "$W/ok/E/stack.env" ] && [ -s "$W/ok/E/cleanup.env" ] && ! grep -q "^HOSTED_MIGRATION_PASSWORD" "$W/ok/E/stack.env" "$W/ok/E/cleanup.env"'
yes_ "the clean pass reports the baseline path: evictions before=0 after=0, equal reset times; FAILED stays 0" 'L="$(printf "%s\n" "$REPORT" | grep "^PASS pg_stat_statements holds no")"; case "$L" in *"evictions: before=0 after=0, "*) ;; *) exit 1;; esac; r="${L#*stats_reset: before=}"; [ "${r%% *}" = "$(echo "${r##*after=}" | tr -d ")")" ] && printf "%s" "$OUT" | grep -q "^FAILED-FLAG=0"'
yes_ "no secret value (migration, runtime, maintenance, master, canary, client secret, keys) appears in the stage output or the report" '[ "$(leaks)" = 0 ]'
yes_ "no statement text appears in the stage output or the report" '[ "$(statement_text)" = 0 ]'
OK_OUT="$OUT"; [ -n "${SHOW_OUT:-}" ] && printf "%s
" "$OUT" | tail -${SHOW_OUT} | cut -c1-300; [ -n "${ONLY_FIRST:-}" ] && { echo "(stopped after case 1: ONLY_FIRST)"; exit 0; }

yes_ "an ordinary run's stack environment has no rehearsal profile, setting or run id" '! grep -qE "REHEARSAL|HOSTED_PROFILES" "$W/ok/E/stack.env"'
echo "=== 1b. a rehearsal run: the marker is written with the migration role and the runtime role can only read it"
run_case reh REHEARSAL=yes REHEARSAL_RUN_ID=rehearsal-it-002
yes_ "no FAIL line; the marker exists for this run, and the runtime role can read it and cannot insert, update or delete" '! printf "%s\n" "$REPORT" | grep -q "^FAIL" && printf "%s\n" "$REPORT" | grep -q "^PASS rehearsal marker for this run exists" && printf "%s\n" "$REPORT" | grep -q "^PASS the runtime role can read the rehearsal marker and cannot write it"'
yes_ "the rehearsal stack environment names the rehearsal profile, the run id, the enabled flag and a harmless PT0S start offset" 'f="$W/reh/E/stack.env"; grep -q "^HOSTED_PROFILES=hosted,rehearsal\$" "$f" && grep -q "^APP_REHEARSAL_RUN_ID=rehearsal-it-002\$" "$f" && grep -q "^APP_REHEARSAL_TIME_ENABLED=true\$" "$f" && grep -q "^APP_REHEARSAL_TIME_OFFSET=PT0S\$" "$f"'
yes_ "no secret value appears in the rehearsal run's output or report" '[ "$(leaks)" = 0 ]'
yes_ "an ordinary run's stack environment keeps the explanation feature off: no Bedrock or worker setting, and the PDF worker is explicitly false" '! grep -q "HRPAYROLL_EXPLANATION" "$W/ok/E/stack.env" && grep -q "^HRPAYROLL_DOCUMENTS_WORKER_ENABLED=false\$" "$W/ok/E/stack.env"'
echo "=== 1c. optional features requested at launch: PDF worker and Bedrock Mantle over PostgreSQL delivery"
run_case feat DOCUMENTS_WORKER=yes EXPLANATIONS=bedrock-mantle BEDROCK_REGION=eu-west-2 BEDROCK_MODEL_ID=openai.gpt-oss-20b
yes_ "no FAIL line when the optional features are requested" '! printf "%s\n" "$REPORT" | grep -q "^FAIL"'
yes_ "stack.env enables the PDF worker and exactly the Mantle settings (worker, Bedrock, region, model, api=mantle, delivery=postgres) and nothing else" 'f="$W/feat/E/stack.env"; grep -q "^HRPAYROLL_DOCUMENTS_WORKER_ENABLED=true\$" "$f" && grep -q "^HRPAYROLL_EXPLANATION_WORKER_ENABLED=true\$" "$f" && grep -q "^HRPAYROLL_EXPLANATION_BEDROCK_ENABLED=true\$" "$f" && grep -q "^HRPAYROLL_EXPLANATION_BEDROCK_REGION=eu-west-2\$" "$f" && grep -q "^HRPAYROLL_EXPLANATION_BEDROCK_MODEL_ID=openai.gpt-oss-20b\$" "$f" && grep -q "^HRPAYROLL_EXPLANATION_BEDROCK_API=mantle\$" "$f" && grep -q "^HRPAYROLL_EXPLANATION_DELIVERY_MODE=postgres\$" "$f" && [ "$(grep -c "^HRPAYROLL_EXPLANATION" "$f")" = 6 ] && ! grep -qiE "SQS|QUEUE|AWS_ACCESS|AWS_SECRET|API_KEY" "$f"'
yes_ "explanations alone write no review planner setting" '! grep -q "HRPAYROLL_REVIEW" "$W/feat/E/stack.env"'
run_case review EXPLANATIONS=bedrock-mantle BEDROCK_REGION=eu-west-2 BEDROCK_MODEL_ID=openai.gpt-oss-20b HRPAYROLL_REVIEW_PLANNER_ENABLED=true
yes_ "both requested: stack.env turns the review planner on" '! printf "%s\n" "$REPORT" | grep -q "^FAIL" && grep -q "^HRPAYROLL_REVIEW_PLANNER_ENABLED=true\$" "$W/review/E/stack.env"'
run_case alone HRPAYROLL_REVIEW_PLANNER_ENABLED=true
yes_ "the planner without the explanations stops the provision stage with a FAIL line and writes no stack.env" 'printf "%s\n" "$REPORT" | grep -q "^FAIL the review planner needs" && [ ! -e "$W/alone/E/stack.env" ]'
run_case badfeat EXPLANATIONS=bedrock-mantle "BEDROCK_REGION=not a region" BEDROCK_MODEL_ID=openai.gpt-oss-20b
yes_ "an invalid region stops the provision stage with a FAIL line and writes no stack.env" 'printf "%s\n" "$REPORT" | grep -q "^FAIL the explanation settings are invalid" && [ ! -e "$W/badfeat/E/stack.env" ]'
echo "=== 2. the first live run's two failures, reproduced and kept fail-closed"
run_case nocanary TEST_DROP_CANARY=yes
yes_ "a missing probe value fails closed: INCONCLUSIVE (no-secrets), 4 of 5 readable, label 'canary' named (a label, never a value)" 'printf "%s\n" "$REPORT" | grep -q "^FAIL pg_stat_statements INCONCLUSIVE (no-secrets) -- only 4 of 5 secrets were readable" && printf "%s\n" "$REPORT" | grep -q "unreadable: canary"'
yes_ "it did not report that pg_stat_statements is clean" '! printf "%s\n" "$REPORT" | grep -q "^PASS pg_stat_statements holds no"'
yes_ "(missing probe) no secret value or statement text in the output" '[ "$(leaks)" = 0 ] && [ "$(statement_text)" = 0 ]'
# a file nobody listed is still counted: plant one before the stage and one in out/, then run again (the stage must still fail closed)
HS_STRAY="$W/host-stages-stray.sh"; awk '{print} /^  date \+%s > "\$H\/step0.epoch"/{print "  : > \"$H/unlisted.env\"; : > \"$H/unlisted.txt\"; : > \"$H/sec/unlisted\""}' "$HS" > "$HS_STRAY"
HS="$HS_STRAY" run_case stray2
yes_ "an unlisted env file, an unlisted other file and an unlisted secret file are all counted by place" 'printf "%s\n" "$REPORT" | grep -q "^FAIL password retention -- files left in /run/hrp by place: sec=0 env=1 out=0 other=1"'
yes_ "the retention failure names no file and prints no content" '! printf "%s\n%s\n" "$OUT" "$REPORT" | grep -q "unlisted" && [ "$(leaks)" = 0 ]'
run_case leak STUB_LEAK=mig
yes_ "a migration password printed by a container is still caught (container output scan, count only)" 'printf "%s\n" "$REPORT" | grep -q "^FAIL container output: mig_pw -- count=1" && [ "$(leaks)" = 0 ]'
TRACK=on run_case trackon
yes_ "with track_utility ON server-wide the stage refuses BEFORE any password exists (gate unchanged)" 'printf "%s\n" "$REPORT" | grep -q "^FAIL pg_stat_statements.track_utility is off before password SQL" && [ ! -e "$W/trackon/H/sec/mig_pw" ] && ! printf "%s\n" "$REPORT" | grep -q "^PASS step 0"'
echo "=== 3. counter and SQL-error failures keep startup blocked (real stage, real PostgreSQL; the failing read is injected at the edge)"
blocked() { # label: no PASS for the audit, an INCONCLUSIVE FAIL, the FAILED flag set, no secret and no statement text anywhere
  printf "%s
" "$REPORT" | grep -q "^FAIL pg_stat_statements INCONCLUSIVE" && ! printf "%s
" "$REPORT" | grep -q "^PASS pg_stat_statements holds no"     && printf "%s" "$OUT" | grep -q "^FAILED-FLAG=1" && [ "$(leaks)" = 0 ] && [ "$(statement_text)" = 0 ]; }
TEST_AUDIT_MODE=nocounter run_case nocounter
yes_ "eviction counter absent from the audit result: INCONCLUSIVE (no-counter), after=missing, never 'evicted'" 'printf "%s
" "$REPORT" | grep -q "^FAIL pg_stat_statements INCONCLUSIVE (no-counter)" && printf "%s
" "$REPORT" | grep -q "evictions: before=0 after=missing" && ! printf "%s
" "$REPORT" | grep -q "INCONCLUSIVE (evicted)"'
yes_ "(no counter) startup stays blocked, no secret, no statement text" 'blocked'
TEST_AUDIT_MODE=basefail run_case basefail
yes_ "baseline read failed: the stage STOPS before any password (FAIL baseline, no step 0, no secret file, stage never returns)" 'printf "%s\n" "$REPORT" | grep -q "^FAIL pg_stat_statements baseline -- refusing to send passwords; query query-failed, evictions=missing, stats_reset=missing" && ! printf "%s\n" "$REPORT" | grep -q "^PASS step 0" && [ ! -e "$W/basefail/H/sec/mig_pw" ] && ! printf "%s" "$OUT" | grep -q "STAGE-RETURNED"'
yes_ "(baseline failed) no secret value, no statement text" '[ "$(leaks)" = 0 ] && [ "$(statement_text)" = 0 ]'
TEST_AUDIT_MODE=sqlerr run_case sqlerr
yes_ "SQL error whose FIRST line holds the migration password: query-failed and the line is withheld" 'printf "%s
" "$REPORT" | grep -q "^FAIL pg_stat_statements INCONCLUSIVE (query-failed) -- exit 3: (message withheld: it contains a secret)"'
yes_ "(sql error) startup stays blocked, no secret value (even from the first error line), no statement text (the LINE 1 echo)" 'blocked'
PGOPTS="-c pg_stat_statements.max=100" TEST_AUDIT_MODE=evict run_case evict
yes_ "genuine eviction during the run: INCONCLUSIVE (evicted), before and after shown, after greater than before" 'L="$(printf "%s\n" "$REPORT" | grep "^FAIL pg_stat_statements INCONCLUSIVE (evicted)")"; [ -n "$L" ] || exit 1; e="${L#*evictions: before=}"; b="${e%% *}"; a="${e#*after=}"; a="${a%%,*}"; [ "$a" -gt "$b" ]'
TEST_AUDIT_MODE=reset run_case reset
yes_ "statistics reset during the run: INCONCLUSIVE (reset), both timestamps shown" 'printf "%s
" "$REPORT" | grep -q "^FAIL pg_stat_statements INCONCLUSIVE (reset)" && printf "%s
" "$REPORT" | grep -Eq "stats_reset: before=[0-9]+ after=[0-9]+"'
yes_ "(reset) startup stays blocked, no secret, no statement text" 'blocked'
echo "=== 4. the audit views start ABSENT in the hosted audit database (the second live run's failure)"
NO_EXT=1 run_case noext
yes_ "extension absent: provisioning CREATEs it as the master, reads both views and passes BEFORE any password" 'printf "%s\n" "$REPORT" | grep -q "^PASS pg_stat_statements and pg_stat_statements_info exist and are readable in the audit database before any password-bearing SQL"'
yes_ "the setup line comes before the baseline, step 0 and every password line" 'n(){ printf "%s\n" "$REPORT" | grep -n "$1" | head -1 | cut -d: -f1; }; a="$(n "views\|pg_stat_statements_info exist")"; b="$(n "^PASS pg_stat_statements baseline read")"; c="$(n "^PASS step 0")"; [ -n "$a" ] && [ -n "$b" ] && [ -n "$c" ] && [ "$a" -lt "$b" ] && [ "$b" -lt "$c" ]'
yes_ "the whole stage then runs clean: no FAIL, audit PASS with a before/after baseline, FAILED=0" '! printf "%s\n" "$REPORT" | grep -q "^FAIL" && printf "%s\n" "$REPORT" | grep -q "^PASS pg_stat_statements holds no.*evictions: before=0 after=0" && printf "%s" "$OUT" | grep -q "^FAILED-FLAG=0"'
yes_ "(extension absent) no secret value, no statement text" '[ "$(leaks)" = 0 ] && [ "$(statement_text)" = 0 ]'
NOPRELOAD=1 NO_EXT=1 run_case nopreload
yes_ "library not preloaded and no extension: the stage STOPS before any password (setup-failed, first error line only)" 'printf "%s\n" "$REPORT" | grep -q "^FAIL pg_stat_statements setup (setup-failed) -- refusing to send passwords; exit [0-9]*: " && ! printf "%s\n" "$REPORT" | grep -q "^PASS step 0" && [ ! -e "$W/nopreload/H/sec/mig_pw" ] && ! printf "%s" "$OUT" | grep -q "STAGE-RETURNED"'
yes_ "(not preloaded) no secret value, no statement text" '[ "$(leaks)" = 0 ] && [ "$(statement_text)" = 0 ]'
echo "--- static: the cause of each failure"
yes_ "cause 1: the audit probes /sec/canary and the provision stage now creates it (and scans it)" 'grep -q "cat /sec/canary" "$REH/probe-lib.sh" && grep -q "sec/canary" "$OPS/host-stages.sh" && grep -q "maint_pw canary; do" "$OPS/host-stages.sh"'
yes_ "cause 2: run.env (ids only, an *.env file in /run/hrp) is now removed with the other files" 'grep -q "\"\$H/run.env\"" "$OPS/host-stages.sh"'

echo; echo "provision local tests: $PASSES passed, $FAILS failed"
[ "$FAILS" -eq 0 ]
