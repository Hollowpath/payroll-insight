#!/bin/bash
# RUNS ON THE RUNNER (as root, started by 20-checks.sh through Session Manager). One stage per call: prep | step0 | setup | tls | logs | web.
# It prints only PASS / FAIL / INFO lines (names, flags, counts, short classes). Passwords, the synthetic subject and raw tool output
# stay in files under /run/hrp (tmpfs, root-only) and are never echoed. Secrets reach containers only through --env-file or a mounted
# file read by psql's backtick, never on a command line.
set -u
STAGE="${1:?stage}"
: "${BUCKET:?BUCKET is passed by the driver}"
H=/run/hrp
mkdir -p "$H/sec" "$H/dbca" "$H/wrongca" "$H/out" "$H/logs"; chmod 700 "$H"; chmod 755 "$H/sec" "$H/dbca" "$H/wrongca"
umask 077
[ -f "$H/run.env" ] || aws s3 cp "s3://$BUCKET/runner/run.env" "$H/run.env" --region ap-southeast-1 --only-show-errors
. "$H/run.env"
IMG=hrpayroll-hosted-migrate:local
BIMG=hrpayroll-hosted-backend:local
HARD="--read-only --cap-drop ALL --security-opt no-new-privileges --tmpfs /tmp"
ISSUER=https://idp.invalid/pool-1
FAILED=0
note() { echo "$*" | tee -a "$H/report.txt"; }
pass() { note "PASS $1"; }
fail() { note "FAIL $1${2:+ -- $2}"; FAILED=1; }
info() { note "INFO $*"; }
rand() { openssl rand -hex 24; }
sec() { cat "$H/sec/$1"; }

# ---- helpers ---------------------------------------------------------------------------------------------------------------------
mkenv() { local f="$1"; shift; : > "$f"; chmod 600 "$f"; local kv; for kv in "$@"; do printf '%s\n' "$kv" >> "$f"; done; }
withvar() { # envfile KEY VALUE -> path of a modified copy
  local out="$H/tmp-$RANDOM.env"; grep -v "^$2=" "$1" > "$out"; printf '%s=%s\n' "$2" "$3" >> "$out"; chmod 600 "$out"; echo "$out"
}
CADIR="$H/dbca"
dpsql() { local ef="$1"; shift; docker run --rm -i $HARD --env-file "$ef" -v "$CADIR:/dbca:ro" -v "$H/sec:/sec:ro" --entrypoint psql "$IMG" "$@"; }
tlsclass() { # logfile -> class
  if   grep -qiE 'DB_TLS_REQUIRED' "$1"; then echo guard-refused
  elif grep -qiE 'certificate verify failed|unable to get local issuer|self.signed|PKIX path|unable to find valid certification' "$1"; then echo ca-verify-failed
  elif grep -qiE 'does not match host name|server name validation|subject alternative|hostname' "$1"; then echo hostname-mismatch
  elif grep -qiE 'pg_hba|no encryption|SSL (is )?required|SSL off' "$1"; then echo server-refused-plaintext
  else echo other; fi
}
expect_refused() { # description expected-class exit-code logfile
  local c; c="$(tlsclass "$4")"
  if [ "$3" -ne 0 ] && [ "$c" = "$2" ]; then pass "$1 refused ($c)"; else fail "$1" "exit=$3 class=$c expected=$2"; fi
}
opline() { grep -oE 'command=[a-z-]+ (result=[A-Z_]+|refused reason=[A-Z_]+)' "$1" | head -1; }
conn_env() { # file db user passfile
  mkenv "$1" "PGHOST=$DB_HOST" "PGPORT=5432" "PGUSER=$3" "PGPASSWORD=$(sec "$4")" "PGDATABASE=$2" "PGSSLMODE=verify-full" "PGSSLROOTCERT=/dbca/ca.pem" "PGCONNECT_TIMEOUT=15"
}

# ---- setting probes (probe-lib.sh): report what the server returned, never just "not on" ----------------------------------------------
PROBE_LIB="${PROBE_LIB:-/root/probe-lib.sh}"
[ -f "$PROBE_LIB" ] || { echo "FAIL probe-lib.sh is missing on the runner (the driver uploads it before each stage)"; exit 2; }
. "$PROBE_LIB"
PROBE_SECRET_FILES=("$H/sec/master_pw" "$H/sec/mig_pw" "$H/sec/app_pw" "$H/sec/maint_pw" "$H/sec/canary" "$H/sec/subject")
probe_sql() { dpsql "$H/master.env" "$@"; }
setting() { probe_setting "$1" probe_sql; if [ "$PROBE_KIND" = value ]; then printf '%s' "$PROBE_VALUE"; else printf '<%s>' "$PROBE_KIND"; fi; }
describe_setting() { # GUC -> exact value, or the kind of failure with its sanitized detail
  probe_setting "$1" probe_sql
  if [ "$PROBE_KIND" = value ]; then printf "%s='%s'" "$1" "$PROBE_VALUE"; else printf '%s: %s (%s)' "$1" "$PROBE_KIND" "$PROBE_DETAIL"; fi
}
# Informational probe of the server's own view of rds.force_ssl. Four outcomes are told apart. Only "disabled" is a failure: the other
# non-enabled outcomes are INCONCLUSIVE, because enforcement is proven by the separate live plaintext refusal below, not by this read.
check_force_ssl_setting() {
  probe_bool rds.force_ssl probe_sql
  case "$PROBE_KIND" in
    enabled)      pass "rds.force_ssl reads '$PROBE_VALUE' (enabled)" ;;
    disabled)     fail "rds.force_ssl reads '$PROBE_VALUE' (DISABLED)" "the parameter group value is not in effect" ;;
    empty)        info "INCONCLUSIVE rds.force_ssl: EMPTY output. $PROBE_DETAIL" ;;
    query-failed) info "INCONCLUSIVE rds.force_ssl: the QUERY FAILED. $PROBE_DETAIL" ;;
    unset)        info "INCONCLUSIVE rds.force_ssl: NOT EXPOSED to SQL. $PROBE_DETAIL" ;;
    *)            info "INCONCLUSIVE rds.force_ssl: UNEXPECTED value '$PROBE_VALUE'. $PROBE_DETAIL" ;;
  esac
}
# The live proof, kept separate from the setting read: a plaintext client must be rejected by RDS itself.
check_plaintext_refused() { # label
  dpsql "$(withvar "$H/master.env" PGSSLMODE disable)" -Atq -c "select 1" > "$H/out/plain-$1.log" 2>&1; local rc=$?
  expect_refused "$1 RDS rejects plaintext (sslmode=disable)" server-refused-plaintext "$rc" "$H/out/plain-$1.log"
}
finish() { aws s3 cp "$H/report.txt" "s3://$BUCKET/reports/report.txt" --region "$REGION" --only-show-errors; exit "$FAILED"; }

# ---- stage: prep -----------------------------------------------------------------------------------------------------------------
stage_prep() {
  for i in $(seq 1 60); do docker info >/dev/null 2>&1 && break; sleep 5; done
  docker info >/dev/null 2>&1 && pass "docker ready" || { fail "docker ready"; finish; }
  aws s3 cp "s3://$BUCKET/images/migrate.tar.gz" - --region "$REGION" --only-show-errors | gunzip | docker load >/dev/null
  aws s3 cp "s3://$BUCKET/images/backend.tar.gz" - --region "$REGION" --only-show-errors | gunzip | docker load >/dev/null
  docker image inspect "$IMG" "$BIMG" >/dev/null 2>&1 && pass "images loaded" || { fail "images loaded"; finish; }

  curl -fsS https://truststore.pki.rds.amazonaws.com/global/global-bundle.pem -o "$H/dbca/ca.pem" && chmod 644 "$H/dbca/ca.pem"
  info "RDS CA bundle sha256 prefix $(sha256sum "$H/dbca/ca.pem" | cut -c1-16), certificates $(grep -c 'BEGIN CERTIFICATE' "$H/dbca/ca.pem")"
  openssl req -x509 -newkey rsa:2048 -nodes -keyout /dev/null -out "$H/wrongca/ca.pem" -days 1 -subj "/CN=hrp-wrong-ca" 2>/dev/null && chmod 644 "$H/wrongca/ca.pem"

  aws s3 cp "s3://$BUCKET/secrets/master.pw" "$H/sec/master_pw" --region "$REGION" --only-show-errors
  for s in mig_pw app_pw maint_pw; do rand > "$H/sec/$s"; done
  echo "CANARY-$(openssl rand -hex 12)" > "$H/sec/canary"
  echo "rehearsal-subject-$(openssl rand -hex 12)" > "$H/sec/subject"
  chmod 644 "$H/sec/"*
  for s in master_pw mig_pw app_pw maint_pw canary subject; do [ -s "$H/sec/$s" ] || { fail "secret $s present"; finish; }; done

  DBIP="$(getent hosts "$DB_HOST" | awk '{print $1}' | head -1)"; echo "$DBIP" > "$H/db_ip"
  case "$DBIP" in 10.77.*) pass "endpoint resolves to a private address (10.77.x.x)";; *) fail "endpoint resolves to a private address" "got a non-10.77 address";; esac

  conn_env "$H/master.env" postgres rehearsal_master master_pw
  conn_env "$H/mig.env" hrpayroll hrpayroll_migrator mig_pw
  conn_env "$H/app.env" hrpayroll hrpayroll_app app_pw
  conn_env "$H/maint.env" hrpayroll hrpayroll_maint maint_pw
  R="$(dpsql "$H/master.env" -Atq -F, -c "select current_setting('server_version'), s.ssl, s.version from pg_stat_ssl s where s.pid=pg_backend_pid()" 2>"$H/out/prep-psql.err")"
  echo "$R" | grep -qE "^$(echo "$ENGINE_VERSION" | sed 's/\./\\./g'),t,TLSv1\.[23]$" && pass "master login with verify-full: engine $ENGINE_VERSION over TLS ($R)" || fail "master login with verify-full" "got '$R'"
  check_force_ssl_setting           # the server's own report of the setting (informational unless it says disabled)
  check_plaintext_refused prep      # the live proof, separate: RDS must reject a plaintext client
}

# ---- stage: step0 (master user; logging is none/panic in the parameter group, set by 10-create.sh) -------------------------------------
stage_step0() {
  [ "$(setting log_statement)" = none ] && [ "$(setting log_min_error_statement)" = panic ] && pass "step 0 runs with log_statement=none, log_min_error_statement=panic" \
    || { fail "logging is none/panic before step 0" "refusing to send passwords; $(describe_setting log_statement); $(describe_setting log_min_error_statement)"; finish; }
  # Utility statements keep their literal text in pg_stat_statements when track_utility is on (found in the second rehearsal). The guard at the top of
  # the SAME session turns it off and verifies it; if that cannot be verified psql stops before the password statement. The start time is kept so
  # the logs stage can refuse a pass that rests on a statistics reset.
  date +%s > "$H/step0.epoch"
  { pgss_guard_sql; cat <<'SQL'
\set mig hrpayroll_migrator
\set db hrpayroll
\set pw `cat /sec/mig_pw`
CREATE ROLE :"mig" LOGIN NOSUPERUSER NOCREATEDB CREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD :'pw';
GRANT :"mig" TO CURRENT_USER WITH INHERIT FALSE, SET TRUE;
CREATE DATABASE :"db" OWNER :"mig";
SQL
  } | dpsql "$H/master.env" -v ON_ERROR_STOP=1 -q -d postgres -f - > "$H/out/step0.log" 2>&1
  S0=${PIPESTATUS[1]}
  if grep -q '^REFUSED: pg_stat_statements.track_utility' "$H/out/step0.log"; then
    fail "step 0 refused: pg_stat_statements.track_utility=off could not be verified in the session; the migration password was NOT sent" "$(describe_setting pg_stat_statements.track_utility)"; finish
  fi
  [ "$S0" -eq 0 ] && pass "step 0: track_utility=off verified in the session, then migration role and database created by the master" || { fail "step 0 role and database" "see /run/hrp/out/step0.log on the runner"; finish; }
  if dpsql "$H/master.env" -v ON_ERROR_STOP=1 -q -d postgres -c "GRANT SET ON PARAMETER log_min_error_statement, log_error_verbosity, log_statement, log_min_duration_statement TO hrpayroll_migrator" > "$H/out/grant.log" 2>&1; then
    pass "GRANT SET ON PARAMETER accepted by RDS (runbook item 2)"; rm -f "$H/grant_refused"
  else
    touch "$H/grant_refused"; info "FINDING GRANT SET ON PARAMETER was refused by RDS: $(head -1 "$H/out/grant.log" | cut -c1-160)"
  fi
  [ "$(dpsql "$H/mig.env" -Atq -c "select current_user, (select rolsuper from pg_roles where rolname=current_user), (select rolcreaterole from pg_roles where rolname=current_user), pg_catalog.pg_get_userbyid(datdba) from pg_database where datname='hrpayroll'" 2>/dev/null | tr '|' ',')" = "hrpayroll_migrator,f,t,hrpayroll_migrator" ] \
    && pass "migration account logs in (non-superuser, CREATEROLE) and owns the hosted database" || fail "migration account and database owner"
}

# ---- stage: setup (ddl logging is on; migrations, role provisioning, operator, cleanup) ---------------------------------------------
stage_setup() {
  [ "$(setting log_statement)" = ddl ] && [ "$(setting log_min_error_statement)" = error ] && pass "logging is ddl/error for the provisioning runs" || { fail "logging is ddl/error" "$(describe_setting log_statement); $(describe_setting log_min_error_statement)"; finish; }
  # Every later session (migrate, operator, cleanup) cannot carry a session guard, so the SERVER value must already be off: refuse otherwise.
  probe_setting pg_stat_statements.track_utility probe_sql
  if [ "$PROBE_KIND" = value ] && [ "$PROBE_VALUE" = off ]; then pass "pg_stat_statements.track_utility is off server-wide before any password-bearing SQL"
  else fail "pg_stat_statements.track_utility is off server-wide before password SQL" "refusing to send passwords; $(describe_setting pg_stat_statements.track_utility)"; finish; fi
  dpsql "$H/master.env" -v ON_ERROR_STOP=1 -q -d postgres -f - > "$H/out/canary.log" 2>&1 <<'SQL'
\set cv `cat /sec/canary`
CREATE ROLE canary_probe LOGIN PASSWORD :'cv';
DROP ROLE canary_probe;
SQL
  [ $? -eq 0 ] && pass "positive control statement sent (CREATE ROLE with a throwaway canary)" || fail "positive control statement"

  mkenv "$H/migrate.env" "POSTGRES_HOST=$DB_HOST" "POSTGRES_DB=hrpayroll" "POSTGRES_USER=hrpayroll_migrator" "POSTGRES_PASSWORD=$(sec mig_pw)" \
    "DB_TLS_REQUIRED=true" "PGSSLMODE=verify-full" "PGSSLROOTCERT=/dbca/ca.pem" "APP_DB_PASSWORD=$(sec app_pw)"
  docker run --rm $HARD --env-file "$H/migrate.env" -v "$CADIR:/dbca:ro" "$IMG" > "$H/out/migrate.log" 2>&1; rc=$?
  if [ -e "$H/grant_refused" ]; then
    [ $rc -ne 0 ] && pass "migrate fails closed when RDS refused GRANT SET ON PARAMETER (safety property holds)" || fail "migrate must fail closed without the logging grants"
    info "STOP: step 0 needs an owner decision (see the FINDING above); the rest of the run is not meaningful"; finish
  fi
  [ $rc -eq 0 ] && grep -q 'migrate: done' "$H/out/migrate.log" && pass "migrate: runtime role provisioned and Flyway applied (exit 0)" || { fail "migrate" "exit=$rc; see /run/hrp/out/migrate.log"; finish; }

  IFS=, read -r ok total max <<<"$(dpsql "$H/mig.env" -Atq -F, -c "select count(*) filter (where success), count(*), coalesce(max(version::int) filter (where version ~ '^[0-9]+\$'),0) from flyway_schema_history" 2>/dev/null)"
  [ "${ok:-x}" = "${total:-y}" ] && [ "${max:-0}" = 18 ] && pass "flyway_schema_history: $ok rows, all success, highest version V$max" || fail "flyway_schema_history" "ok=$ok total=$total max=$max"

  mkenv "$H/maintprov.env" "POSTGRES_HOST=$DB_HOST" "POSTGRES_DB=hrpayroll" "POSTGRES_USER=hrpayroll_migrator" "POSTGRES_PASSWORD=$(sec mig_pw)" \
    "DB_TLS_REQUIRED=true" "PGSSLMODE=verify-full" "PGSSLROOTCERT=/dbca/ca.pem" "MAINT_DB_PASSWORD=$(sec maint_pw)"
  docker run --rm $HARD --env-file "$H/maintprov.env" -v "$CADIR:/dbca:ro" --entrypoint sh "$IMG" /usr/local/bin/provision-maintenance.sh > "$H/out/provmaint.log" 2>&1
  [ $? -eq 0 ] && pass "provision-maintenance: hrpayroll_maint login and CONNECT" || fail "provision-maintenance" "see /run/hrp/out/provmaint.log"

  [ "$(dpsql "$H/mig.env" -Atq -F, -c "select rolname,rolsuper,rolcreaterole,rolcreatedb,rolreplication,rolbypassrls,rolcanlogin from pg_roles where rolname in ('hrpayroll_app','hrpayroll_maint') order by 1" 2>/dev/null | tr '\n' ';')" = "hrpayroll_app,f,f,f,f,f,t;hrpayroll_maint,f,f,f,f,f,t;" ] \
    && pass "runtime and maintenance roles: login, no superuser/createrole/createdb/replication/bypassrls" || fail "role attributes"
  for who in app maint; do
    [ "$(dpsql "$H/$who.env" -Atq -c "select current_user" 2>/dev/null)" = "hrpayroll_$who" ] && pass "hrpayroll_$who logs in to the hosted database over verify-full" || fail "hrpayroll_$who login"
  done
  dpsql "$H/maint.env" -Atq -d postgres -c "select 1" >/dev/null 2>&1 && info "hrpayroll_maint CAN connect to the postgres database (PUBLIC keeps CONNECT there; owner to review for the real instance)" || info "hrpayroll_maint cannot connect to the postgres database"

  docker run --rm $HARD --env-file "$H/migrate.env" -v "$CADIR:/dbca:ro" "$IMG" > "$H/out/migrate2.log" 2>&1; rc=$?
  IFS=, read -r ok2 total2 _ <<<"$(dpsql "$H/mig.env" -Atq -F, -c "select count(*) filter (where success), count(*), 0 from flyway_schema_history" 2>/dev/null)"
  [ $rc -eq 0 ] && [ "$total2" = "$total" ] && pass "second migrate run is a no-op ($total2 history rows)" || fail "second migrate run" "exit=$rc rows=$total2"
  docker run --rm $HARD --env-file "$H/migrate.env" -v "$CADIR:/dbca:ro" "$IMG" flyway > "$H/out/migrate-flyway.log" 2>&1
  [ $? -eq 0 ] && pass "migrate flyway (Flyway alone) succeeds" || fail "migrate flyway"

  mkenv "$H/operator.env" "SPRING_PROFILES_ACTIVE=hosted,operator" "DB_URL=jdbc:postgresql://$DB_HOST:5432/hrpayroll?sslmode=verify-full&sslrootcert=/dbca/ca.pem" \
    "DB_USERNAME=hrpayroll_app" "DB_PASSWORD=$(sec app_pw)" "APP_HOSTED_ISSUER=$ISSUER" "APP_HOSTED_OPERATOR_ISSUER=$ISSUER" \
    "APP_HOSTED_OPERATOR_EVIDENCE_CODES=EVD_RDS" "APP_HOSTED_OPERATOR_COMMAND=provision-admin" "APP_HOSTED_OPERATOR_SUBJECT=$(sec subject)" \
    "APP_HOSTED_OPERATOR_ADMIN_EMAIL=admin@example.invalid" "APP_HOSTED_OPERATOR_DISPLAY_NAME=Rehearsal Admin" "APP_HOSTED_OPERATOR_LABEL=rds-rehearsal" \
    "APP_HOSTED_OPERATOR_EVIDENCE_CODE=EVD_RDS" "APP_HOSTED_OPERATOR_ATTESTATION_REFERENCE=RDS-RUN" "APP_HOSTED_OPERATOR_CONFIRMED=true" \
    "JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=60 -XX:+UseSerialGC"
  docker run --rm $HARD --env-file "$H/operator.env" -v "$CADIR:/dbca:ro" "$BIMG" > "$H/out/operator1.log" 2>&1
  docker run --rm $HARD --env-file "$H/operator.env" -v "$CADIR:/dbca:ro" "$BIMG" > "$H/out/operator2.log" 2>&1
  L1="$(opline "$H/out/operator1.log")"; L2="$(opline "$H/out/operator2.log")"
  case "$L1" in *result=CREATED*) pass "operator provision-admin: $L1";; *) fail "operator provision-admin (first run)" "${L1:-no result line}";; esac
  case "$L2" in *result=NO_CHANGE*) pass "operator provision-admin repeat: $L2";; *) fail "operator provision-admin (repeat)" "${L2:-no result line}";; esac

  mkenv "$H/cleanup.env" "SPRING_PROFILES_ACTIVE=hosted,maintenance" "DB_URL=jdbc:postgresql://$DB_HOST:5432/hrpayroll?sslmode=verify-full&sslrootcert=/dbca/ca.pem" \
    "DB_USERNAME=hrpayroll_maint" "DB_PASSWORD=$(sec maint_pw)" "JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=60 -XX:+UseSerialGC"
  docker run --rm $HARD --env-file "$H/cleanup.env" -v "$CADIR:/dbca:ro" "$BIMG" > "$H/out/cleanup.log" 2>&1; rc=$?
  [ $rc -eq 0 ] && grep -q 'complete=true' "$H/out/cleanup.log" && pass "cleanup as hrpayroll_maint: complete=true" || fail "cleanup as hrpayroll_maint" "exit=$rc"
}

# ---- stage: tls -----------------------------------------------------------------------------------------------------------------------
# Two separate questions, proven separately:
#  (A) Do the hosted LAUNCH PATHS refuse weaker modes before they connect? That has nothing to do with RDS. It is proven offline, free and
#      before any resource exists, by ops/rds-rehearsal/06-local-launch-guards.sh (not here).
#  (B) What does RDS itself do? This stage:
#      B1 the right client settings (verify-full + the RDS bundle) connect over TLS;
#      B2 RDS REJECTS plaintext (rds.force_ssl=1);
#      B3 verify-full FAILS with the wrong host name or the wrong CA. That is the CLIENT's verification, not a server rule;
#      B4 informational: a client using sslmode=prefer is ACCEPTED when it negotiates TLS. RDS does not demand verification, so RDS does
#         not refuse prefer; the protection against it is the launch-path guard of (A), and verify-full of B3.
stage_tls() {
  DBIP="$(cat "$H/db_ip")"
  # B1 right settings connect over TLS
  for who in mig app maint; do
    R="$(dpsql "$H/$who.env" -Atq -F, -c "select s.ssl, s.version from pg_stat_ssl s where s.pid=pg_backend_pid()" 2>/dev/null)"
    echo "$R" | grep -qE '^t,TLSv1\.[23]$' && pass "B1 psql $who session: verify-full connected over TLS ($R)" || fail "B1 psql $who session over TLS" "got '$R'"
  done
  # B2 RDS rejects plaintext
  check_plaintext_refused B2
  # B3 verify-full fails with the wrong host name or the wrong CA (client-side verification), for every consumer
  dpsql "$(withvar "$H/master.env" PGHOST "$DBIP")" -Atq -c "select 1" > "$H/out/t1.log" 2>&1; expect_refused "B3 psql verify-full with the private IP as host" hostname-mismatch $? "$H/out/t1.log"
  CADIR="$H/wrongca"; dpsql "$H/master.env" -Atq -c "select 1" > "$H/out/t2.log" 2>&1; expect_refused "B3 psql verify-full with a wrong CA" ca-verify-failed $? "$H/out/t2.log"; CADIR="$H/dbca"
  docker run --rm $HARD --env-file "$(withvar "$H/migrate.env" POSTGRES_HOST "$DBIP")" -v "$CADIR:/dbca:ro" "$IMG" flyway > "$H/out/t5.log" 2>&1; expect_refused "B3 Flyway verify-full with the private IP as host" hostname-mismatch $? "$H/out/t5.log"
  docker run --rm $HARD --env-file "$H/migrate.env" -v "$H/wrongca:/dbca:ro" "$IMG" flyway > "$H/out/t6.log" 2>&1; expect_refused "B3 Flyway verify-full with a wrong CA" ca-verify-failed $? "$H/out/t6.log"
  docker run --rm $HARD --env-file "$(withvar "$H/operator.env" DB_URL "jdbc:postgresql://$DBIP:5432/hrpayroll?sslmode=verify-full&sslrootcert=/dbca/ca.pem")" -v "$CADIR:/dbca:ro" "$BIMG" > "$H/out/t7.log" 2>&1; rc=$?
  [ -z "$(opline "$H/out/t7.log")" ] && expect_refused "B3 operator verify-full with the private IP as host" hostname-mismatch $rc "$H/out/t7.log" || fail "B3 operator with the private IP as host" "it produced a result line"
  docker run --rm $HARD --env-file "$H/operator.env" -v "$H/wrongca:/dbca:ro" "$BIMG" > "$H/out/t8.log" 2>&1; rc=$?
  [ -z "$(opline "$H/out/t8.log")" ] && expect_refused "B3 operator verify-full with a wrong CA" ca-verify-failed $rc "$H/out/t8.log" || fail "B3 operator with a wrong CA" "it produced a result line"
  docker run --rm $HARD --env-file "$H/cleanup.env" -v "$H/wrongca:/dbca:ro" "$BIMG" > "$H/out/t9.log" 2>&1; expect_refused "B3 cleanup verify-full with a wrong CA" ca-verify-failed $? "$H/out/t9.log"
  docker run --rm $HARD --env-file "$(withvar "$H/cleanup.env" DB_URL "jdbc:postgresql://$DBIP:5432/hrpayroll?sslmode=verify-full&sslrootcert=/dbca/ca.pem")" -v "$CADIR:/dbca:ro" "$BIMG" > "$H/out/t10.log" 2>&1; expect_refused "B3 cleanup verify-full with the private IP as host" hostname-mismatch $? "$H/out/t10.log"
  # B4 informational: RDS does not refuse sslmode=prefer when TLS is negotiated
  R="$(dpsql "$(withvar "$H/master.env" PGSSLMODE prefer)" -Atq -F, -c "select s.ssl, s.version from pg_stat_ssl s where s.pid=pg_backend_pid()" 2>/dev/null)"
  if echo "$R" | grep -qE '^t,TLSv1\.[23]$'; then
    pass "B4 sslmode=prefer was ACCEPTED because TLS was negotiated ($R): RDS does not enforce client verification, so the launch-path guard (06-local-launch-guards.sh) and verify-full are what stop weaker client modes"
  else
    info "B4 sslmode=prefer connection result '$R' (not an acceptance criterion: RDS is not expected to refuse prefer when TLS is negotiated)"
  fi
  info "JDBC consumers that connected correctly under verify-full: Flyway, operator, cleanup (setup stage); TLS is also forced by rds.force_ssl=on"
}

# ---- stage: logs (password-safe logging) -----------------------------------------------------------------------------------------------
fetch_logs() {
  rm -f "$H/logs/"*
  local files f; files="$(aws rds describe-db-log-files --region "$REGION" --db-instance-identifier "$DB_ID" --filename-contains postgresql.log --query 'DescribeDBLogFiles[].LogFileName' --output text)"
  for f in $files; do aws rds download-db-log-file-portion --region "$REGION" --db-instance-identifier "$DB_ID" --log-file-name "$f" --starting-token 0 --output text > "$H/logs/$(echo "$f" | tr '/' '_')" 2>/dev/null; done
}
count_in() { # secretfile path... -> number of lines containing the secret (never prints the secret)
  local sf="$1"; shift; [ -s "$sf" ] || { echo "-1"; return; }
  cat "$@" 2>/dev/null | grep -cF -f "$sf"
}
stage_logs() {
  dpsql "$H/master.env" -q -d postgres -c "CREATE EXTENSION IF NOT EXISTS pg_stat_statements" > "$H/out/pgss.log" 2>&1 && PGSS=1 || { PGSS=0; info "pg_stat_statements could not be created: $(head -1 "$H/out/pgss.log" | cut -c1-140)"; }
  info "waiting for RDS to publish the log (up to 4 attempts, 60 s apart)"
  local n=0 try
  for try in 1 2 3 4; do sleep 60; fetch_logs; n="$(count_in "$H/sec/canary" "$H/logs/"*)"; [ "$n" -ge 1 ] && break; done
  [ "$n" -ge 1 ] && pass "positive control: the RDS log contains the canary password statement ($n line(s)); the log WOULD record a password" || fail "positive control" "canary not found in the RDS log after 4 attempts; the zero counts below prove nothing"
  for s in master_pw mig_pw app_pw maint_pw; do
    c="$(count_in "$H/sec/$s" "$H/logs/"*)"; [ "$c" = 0 ] && pass "RDS log: no occurrence of $s (count 0)" || fail "RDS log: $s" "count=$c"
  done
  for s in master_pw mig_pw app_pw maint_pw subject; do
    c="$(count_in "$H/sec/$s" "$H/out/"*.log)"; [ "$c" = 0 ] && pass "container output: no occurrence of $s (count 0)" || fail "container output: $s" "count=$c"
  done
  c="$(cat "$H/out/"*.log 2>/dev/null | grep -c 'admin@example.invalid')"; [ "$c" = 0 ] && pass "container output: no admin email (count 0)" || fail "container output: admin email" "count=$c"
  if [ "$PGSS" = 1 ]; then
    # Counts and statement types only, never text. A zero count passes only with track_utility off, no statistics reset after step 0 began,
    # no eviction and a non-empty view; a reset can never establish a pass (and is never performed by these scripts).
    pgss_audit probe_sql "$(cat "$H/step0.epoch" 2>/dev/null)"
    case "$PGSS_VERDICT" in
      ok)           pass "pg_stat_statements holds no runtime, maintenance, migration or master password and no canary ($PGSS_DETAIL)" ;;
      leak)         fail "pg_stat_statements" "a password-bearing statement is stored: $PGSS_DETAIL" ;;
      *)            fail "pg_stat_statements INCONCLUSIVE ($PGSS_VERDICT)" "$PGSS_DETAIL" ;;
    esac
  else
    fail "pg_stat_statements INCONCLUSIVE" "the extension could not be created, so the view was not audited"
  fi
}

# ---- stage: web (optional) ---------------------------------------------------------------------------------------------------------
stage_web() {
  mkenv "$H/web.env" "SPRING_PROFILES_ACTIVE=hosted" "DB_URL=jdbc:postgresql://$DB_HOST:5432/hrpayroll?sslmode=verify-full&sslrootcert=/dbca/ca.pem" \
    "DB_USERNAME=hrpayroll_app" "DB_PASSWORD=$(sec app_pw)" "APP_HOSTED_ISSUER=$ISSUER" "APP_HOSTED_CLIENT_ID=rehearsal-client-id" "APP_HOSTED_CLIENT_SECRET=$(rand)" \
    "APP_HOSTED_APP_ORIGIN=https://app.invalid" "APP_HOSTED_REDIRECT_URI=https://app.invalid/api/auth/hosted/callback" \
    "APP_HOSTED_AUTHORIZE_ENDPOINT=https://idp.invalid/authorize" "APP_HOSTED_TOKEN_ENDPOINT=https://idp.invalid/token" \
    "APP_HOSTED_REVOCATION_ENDPOINT=https://idp.invalid/revoke" "APP_HOSTED_LOGOUT_ENDPOINT=https://idp.invalid/logout" \
    "APP_HOSTED_SIGNED_OUT_URI=https://app.invalid/login" "APP_HOSTED_DISCOVERY_URI=$ISSUER/.well-known/openid-configuration" "APP_HOSTED_JWKS_URI=$ISSUER/jwks" \
    "APP_HOSTED_PKCE_KEY=$(openssl rand -base64 32)" "APP_HOSTED_CSRF_KEY=$(openssl rand -base64 32)" \
    "HRPAYROLL_DOCUMENTS_ROOT=/app/data/documents" "HRPAYROLL_DOCUMENTS_WORKER_ENABLED=false" "JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=60 -XX:+UseSerialGC"
  docker rm -f hrp-web hrp-web2 >/dev/null 2>&1
  docker run -d --name hrp-web $HARD -v hrp-docs:/app/data/documents --env-file "$H/web.env" -v "$H/dbca:/dbca:ro" "$BIMG" >/dev/null
  local up=0 i
  for i in $(seq 1 30); do docker exec hrp-web wget -q -O /dev/null http://127.0.0.1:8080/actuator/health >/dev/null 2>&1 && { up=1; break; }; [ "$(docker inspect -f '{{.State.Running}}' hrp-web)" = true ] || break; sleep 5; done
  docker logs hrp-web > "$H/out/web.log" 2>&1
  [ $up = 1 ] && pass "web application started as hrpayroll_app and /actuator/health is UP (verify-full)" || fail "web application health" "class=$(tlsclass "$H/out/web.log")"
  docker rm -f hrp-web >/dev/null 2>&1
  docker run -d --name hrp-web2 $HARD -v hrp-docs:/app/data/documents --env-file "$H/web.env" -v "$H/wrongca:/dbca:ro" "$BIMG" >/dev/null
  for i in $(seq 1 30); do [ "$(docker inspect -f '{{.State.Running}}' hrp-web2)" = true ] || break; sleep 5; done
  docker logs hrp-web2 > "$H/out/web2.log" 2>&1
  [ "$(docker inspect -f '{{.State.Running}}' hrp-web2)" = false ] && expect_refused "web application with a wrong CA" ca-verify-failed 1 "$H/out/web2.log" || fail "web application with a wrong CA" "it kept running"
  docker rm -f hrp-web2 >/dev/null 2>&1
}

case "$STAGE" in
  prep)  stage_prep ;;
  step0) stage_step0 ;;
  setup) stage_setup ;;
  tls)   stage_tls ;;
  logs)  stage_logs ;;
  web)   stage_web ;;
  *) echo "unknown stage"; FAILED=1 ;;
esac
finish
