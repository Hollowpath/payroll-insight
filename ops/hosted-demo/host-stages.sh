#!/bin/bash
# RUNS ON THE DEMO HOST (as root, started by 40-stages.sh / 30-certificate.sh / 60-backup.sh through Session Manager). One stage per call:
#   prep | cert-install | cert-http01 | provision | up | quiesce | resume | verify-payslips | link-officer | employee-account | rehearsal-clock
# Prints only PASS / FAIL / INFO lines (names, flags, counts, short classes). Passwords and raw tool output stay in files under /run/hrp (tmpfs) or
# /etc/hrp (root, 0600) and are never echoed; secrets reach containers only through --env-file, never a command line. NOT EXECUTED YET: the stage
# logic is adapted from ops/rds-rehearsal/runner-checks.sh (rehearsal run 4 passed live), the demo-specific parts are new and unproven.
set -u
STAGE="${1:?stage}"
: "${BUCKET:?BUCKET is passed by the driver}"
H=/run/hrp; E=/etc/hrp; OPT=/opt/hrp; DOCS=/srv/hrp/documents
mkdir -p "$H/sec" "$H/out" "$E/tls" "$E/dbca" "$H/wrongca" "$OPT/hosted"; chmod 700 "$H" "$E"; chmod 755 "$E/dbca" "$H/wrongca" "$H/sec"
umask 077
REGION=ap-southeast-1
aws s3 cp "s3://$BUCKET/runner/run.env" "$H/run.env" --region "$REGION" --only-show-errors || { echo "FAIL run.env is not in the bucket (10-launch.sh uploads it, without DB_HOST first and complete once the database is available)"; exit 2; }
. "$H/run.env"      # REGION DB_ID DB_HOST BUCKET ENGINE_VERSION DEMO_HOST DATA_VOLUME_ID DEADLINE_EPOCH (names and ids only; DB_HOST after the database exists)
case "$STAGE" in prep|provision|up|verify-payslips|link-officer|employee-account) : "${DB_HOST:?DB_HOST is not in run.env yet: the database is not available}";; esac
for f in probe-lib.sh cert-lib.sh payslip-lib.sh; do [ -f "/root/$f" ] || { echo "FAIL /root/$f is missing (the driver uploads it before each stage)"; exit 2; }; done
. /root/probe-lib.sh; . /root/cert-lib.sh; . /root/payslip-lib.sh
MIGIMG=hrpayroll-hosted-migrate:local
HARD="--read-only --cap-drop ALL --security-opt no-new-privileges --tmpfs /tmp"
CADIR="$E/dbca"
FAILED=0
note() { echo "$*" | tee -a "$H/report-$STAGE.txt"; }
pass() { note "PASS $1"; }
fail() { note "FAIL $1${2:+ -- $2}"; FAILED=1; }
info() { note "INFO $*"; }
rand() { openssl rand -hex 24; }
sec() { cat "$H/sec/$1"; }
mkenv() { local f="$1"; shift; : > "$f"; chmod 600 "$f"; local kv; for kv in "$@"; do printf '%s\n' "$kv" >> "$f"; done; }
withvar() { local out="$H/tmp-$RANDOM.env"; grep -v "^$2=" "$1" > "$out"; printf '%s=%s\n' "$2" "$3" >> "$out"; chmod 600 "$out"; echo "$out"; }
dc() { docker compose -p hrpayroll-hosted -f "$OPT/docker-compose.hosted.yml" -f "$OPT/docker-compose.hosted-demo.yml" "$@"; }
dpsql() { local ef="$1"; shift; docker run --rm -i $HARD --env-file "$ef" -v "$CADIR:/dbca:ro" -v "$H/sec:/sec:ro" --entrypoint psql "$MIGIMG" "$@"; }
conn_env() { mkenv "$1" "PGHOST=$DB_HOST" "PGPORT=5432" "PGUSER=$3" "PGPASSWORD=$(sec "$4")" "PGDATABASE=$2" "PGSSLMODE=verify-full" "PGSSLROOTCERT=/dbca/ca.pem" "PGCONNECT_TIMEOUT=15"; }
tlsclass() {
  if   grep -qiE 'DB_TLS_REQUIRED' "$1"; then echo guard-refused
  elif grep -qiE 'certificate verify failed|unable to get local issuer|self.signed|PKIX path|unable to find valid certification' "$1"; then echo ca-verify-failed
  elif grep -qiE 'does not match host name|server name validation|subject alternative|hostname' "$1"; then echo hostname-mismatch
  elif grep -qiE 'pg_hba|no encryption|SSL (is )?required|SSL off' "$1"; then echo server-refused-plaintext
  else echo other; fi
}
expect_refused() { local c; c="$(tlsclass "$4")"; if [ "$3" -ne 0 ] && [ "$c" = "$2" ]; then pass "$1 refused ($c)"; else fail "$1" "exit=$3 class=$c expected=$2"; fi; }
probe_sql() { dpsql "$H/master.env" "$@"; }
describe_setting() { probe_setting "$1" probe_sql; if [ "$PROBE_KIND" = value ]; then printf "%s='%s'" "$1" "$PROBE_VALUE"; else printf '%s: %s (%s)' "$1" "$PROBE_KIND" "$PROBE_DETAIL"; fi; }
finish() { aws s3 cp "$H/report-$STAGE.txt" "s3://$BUCKET/reports/report-$STAGE.txt" --region "$REGION" --only-show-errors 2>/dev/null; exit "$FAILED"; }

# The application settings an optional feature adds to stack.env, one KEY=VALUE per line (nothing at all when the feature is off, so the Compose defaults keep it off).
documents_worker_kv() { if [ "${DOCUMENTS_WORKER:-no}" = yes ]; then echo "HRPAYROLL_DOCUMENTS_WORKER_ENABLED=true"; else echo "HRPAYROLL_DOCUMENTS_WORKER_ENABLED=false"; fi; }
explanation_kv() { # EXPLANATIONS=bedrock-mantle: Bedrock Mantle over PostgreSQL delivery. The daily attempt cap keeps its shipped default (10 per UTC day).
  [ "${EXPLANATIONS:-no}" = bedrock-mantle ] || return 0
  [[ "${BEDROCK_REGION:-}" =~ ^[a-z]{2}(-[a-z]+)+-[0-9]$ ]] && [[ "${BEDROCK_MODEL_ID:-}" =~ ^[A-Za-z0-9._:-]{3,100}$ ]] || return 1
  printf '%s\n' "HRPAYROLL_EXPLANATION_WORKER_ENABLED=true" "HRPAYROLL_EXPLANATION_BEDROCK_ENABLED=true" "HRPAYROLL_EXPLANATION_BEDROCK_REGION=$BEDROCK_REGION" \
    "HRPAYROLL_EXPLANATION_BEDROCK_MODEL_ID=$BEDROCK_MODEL_ID" "HRPAYROLL_EXPLANATION_BEDROCK_API=mantle" "HRPAYROLL_EXPLANATION_DELIVERY_MODE=postgres"
}

review_kv() { # HRPAYROLL_REVIEW_PLANNER_ENABLED=true (run.env): AI Payroll Review may call its planner. Refused without the Mantle explanations, whose client it uses.
  [ "${HRPAYROLL_REVIEW_PLANNER_ENABLED:-false}" = true ] || return 0
  [ "${EXPLANATIONS:-no}" = bedrock-mantle ] || return 1
  echo "HRPAYROLL_REVIEW_PLANNER_ENABLED=true"
}

invitation_kv() { # INVITATIONS=yes (run.env): the app's invitation settings for the pool behind THIS run's issuer; nothing at all when off, so the Compose defaults keep the feature off
  [ "${INVITATIONS:-no}" = yes ] || return 0
  local pool="${COGNITO_ISSUER##*/}"
  [[ "${INVITATION_VALIDITY_DAYS:-}" =~ ^[1-7]$ ]] && [[ "$pool" =~ ^ap-southeast-1_[A-Za-z0-9]+$ ]] && [ "$COGNITO_ISSUER" = "https://cognito-idp.$REGION.amazonaws.com/$pool" ] || return 1
  printf '%s\n' "APP_HOSTED_INVITATIONS_ENABLED=true" "APP_HOSTED_INVITATIONS_USER_POOL_ID=$pool" "APP_HOSTED_INVITATIONS_REGION=$REGION" "APP_HOSTED_INVITATIONS_VALIDITY=P${INVITATION_VALIDITY_DAYS}D"
}

# proxy.conf is bind-mounted into the NON-ROOT nginx (uid 101). This script runs with umask 077, so a plain download would be mode 600 and unreadable to it:
# it is installed 644 (it holds no secret). The TLS private key stays 640 root:101 (install_cert) and is never made world-readable.
install_proxy_conf() { aws s3 cp "s3://$BUCKET/deploy/proxy.conf" "$OPT/hosted/proxy.conf" --region "$REGION" --only-show-errors && chmod 755 "$OPT/hosted" && chmod 644 "$OPT/hosted/proxy.conf"; }

install_cert() { # fullchain privkey : validates (names DEMO_HOST, key matches, outlives the deadline) and installs for the proxy (uid 101 reads the key)
  local out; out="$(cert_check "$1" "$2" "$DEMO_HOST" "$DEADLINE_EPOCH")" || { fail "certificate check" "$(echo "$out" | tr '\n' ';')"; finish; }
  pass "$out"
  install -m 644 "$1" "$E/tls/fullchain.pem"; install -m 640 -g 101 "$2" "$E/tls/privkey.pem" 2>/dev/null || { install -m 640 "$2" "$E/tls/privkey.pem"; chown 0:101 "$E/tls/privkey.pem"; }
  chmod 755 "$E/tls"; [ "$(stat -c %a "$E/tls/privkey.pem")" = 640 ] && pass "private key installed mode 640 (root:101), certificate mode 644" || fail "private key mode"
}

stage_prep() {
  local i
  for i in $(seq 1 60); do docker info >/dev/null 2>&1 && break; sleep 5; done
  docker info >/dev/null 2>&1 && pass "docker ready" || { fail "docker ready"; finish; }
  docker compose version >/dev/null 2>&1 && pass "docker compose plugin present" || { fail "docker compose plugin"; finish; }
  aws s3 cp "s3://$BUCKET/deploy/docker-compose.hosted.yml" "$OPT/docker-compose.hosted.yml" --region "$REGION" --only-show-errors
  aws s3 cp "s3://$BUCKET/deploy/docker-compose.hosted-demo.yml" "$OPT/docker-compose.hosted-demo.yml" --region "$REGION" --only-show-errors
  install_proxy_conf && [ "$(stat -c %a "$OPT/hosted/proxy.conf")" = 644 ] && pass "proxy.conf installed mode 644 (the non-root proxy can read it)" || { fail "proxy.conf install" "download failed or mode is not 644; the non-root proxy could not read it"; finish; }
  for i in migrate backend frontend; do aws s3 cp "s3://$BUCKET/images/$i.tar.gz" - --region "$REGION" --only-show-errors | gunzip | docker load >/dev/null; done
  docker image inspect hrpayroll-hosted-migrate:local hrpayroll-hosted-backend:local hrpayroll-hosted-frontend:local >/dev/null 2>&1 && pass "three images loaded" || { fail "images loaded"; finish; }
  local proxy; proxy="$(sed -n 's/^ *image: *\(nginxinc[^ ]*\) *$/\1/p' "$OPT/docker-compose.hosted.yml" | head -1)"
  docker pull "$proxy" >/dev/null 2>&1 && pass "proxy image pulled by digest" || { fail "proxy image pull" "Docker Hub unreachable or rate-limited"; finish; }

  # data volume: found by its EBS id, formatted only if it holds no filesystem, mounted for the Compose override, owned by the backend's uid
  local dev; dev="/dev/disk/by-id/nvme-Amazon_Elastic_Block_Store_${DATA_VOLUME_ID//-/}"
  for i in $(seq 1 24); do [ -e "$dev" ] && break; sleep 5; done
  if [ -e "$dev" ]; then
    blkid "$dev" >/dev/null 2>&1 || mkfs.xfs -q "$dev"
    mkdir -p "$DOCS"; mountpoint -q "$DOCS" || mount "$dev" "$DOCS"
    grep -q " $DOCS " /etc/fstab || echo "$dev $DOCS xfs defaults,nofail 0 2" >> /etc/fstab
    chown 10001:10001 "$DOCS"; chmod 750 "$DOCS"
    mountpoint -q "$DOCS" && pass "payslip data volume mounted at $DOCS (owner uid 10001)" || fail "payslip data volume mount"
  else fail "payslip data volume device not found"; finish; fi

  curl -fsS https://truststore.pki.rds.amazonaws.com/global/global-bundle.pem -o "$CADIR/ca.pem" && chmod 644 "$CADIR/ca.pem"
  info "RDS CA bundle sha256 prefix $(sha256sum "$CADIR/ca.pem" | cut -c1-16), certificates $(grep -c 'BEGIN CERTIFICATE' "$CADIR/ca.pem")"
  openssl req -x509 -newkey rsa:2048 -nodes -keyout /dev/null -out "$H/wrongca/ca.pem" -days 1 -subj "/CN=hrp-wrong-ca" 2>/dev/null && chmod 644 "$H/wrongca/ca.pem"
  aws s3 cp "s3://$BUCKET/secrets/master.pw" "$H/sec/master_pw" --region "$REGION" --only-show-errors; chmod 644 "$H/sec/master_pw"
  [ -s "$H/sec/master_pw" ] || { fail "master credential present"; finish; }
  local ip; ip="$(getent hosts "$DB_HOST" | awk '{print $1}' | head -1)"; echo "$ip" > "$H/db_ip"
  case "$ip" in 10.78.*) pass "database endpoint resolves to a private address (10.78.x.x)";; *) fail "database endpoint resolves to a private address" "got a non-10.78 address";; esac
  conn_env "$H/master.env" postgres demo_master master_pw

  # the TLS gates, BEFORE any provisioning password exists (the same checks as rehearsal stages prep and tls, B1 to B3)
  local R; R="$(dpsql "$H/master.env" -Atq -F, -c "select current_setting('server_version'), s.ssl, s.version from pg_stat_ssl s where s.pid=pg_backend_pid()" 2>"$H/out/prep-psql.err")"
  echo "$R" | grep -qE "^${ENGINE_VERSION//./\\.},t,TLSv1\.[23]$" && pass "master login with verify-full by host name: engine $ENGINE_VERSION over TLS ($R)" || fail "master login with verify-full" "got '$R'"
  dpsql "$(withvar "$H/master.env" PGSSLMODE disable)" -Atq -c "select 1" > "$H/out/plain.log" 2>&1; expect_refused "RDS rejects plaintext (sslmode=disable)" server-refused-plaintext $? "$H/out/plain.log"
  dpsql "$(withvar "$H/master.env" PGHOST "$ip")" -Atq -c "select 1" > "$H/out/t1.log" 2>&1; expect_refused "verify-full with the private IP as host" hostname-mismatch $? "$H/out/t1.log"
  CADIR="$H/wrongca"; dpsql "$H/master.env" -Atq -c "select 1" > "$H/out/t2.log" 2>&1; expect_refused "verify-full with a wrong CA" ca-verify-failed $? "$H/out/t2.log"; CADIR="$E/dbca"
}

stage_provision() {
  [ -s "$H/sec/master_pw" ] && [ -f "$H/master.env" ] || { fail "prep has not run on this host (no master credential in /run/hrp)"; finish; }
  aws s3 cp "s3://$BUCKET/secrets/cognito.env" "$H/cognito.env" --region "$REGION" --only-show-errors && . "$H/cognito.env"
  : "${COGNITO_ISSUER:?}" "${COGNITO_CLIENT_ID:?}" "${COGNITO_CLIENT_SECRET:?}" "${COGNITO_DOMAIN_HOST:?}" "${ADMIN_SUB:?}"
  # ADMIN_EMAIL is present only for a real-email Administrator run (from the private cognito.env, never from run.env). It was sourced from a file and reaches an env file, so it is shape-checked here.
  [ -z "${ADMIN_EMAIL:-}" ] || [[ "$ADMIN_EMAIL" =~ ^[a-z0-9._%+-]{1,64}@[a-z0-9.-]{1,185}$ ]] || { fail "the Administrator address in cognito.env is not a plain address"; finish; }

  # GATES BEFORE ANY PASSWORD-BEARING SQL. Each prints the exact value the server returned, never just 'not on'.
  [ "$(probe_setting log_statement probe_sql; printf '%s' "$PROBE_VALUE")" = none ] && [ "$(probe_setting log_min_error_statement probe_sql; printf '%s' "$PROBE_VALUE")" = panic ] \
    && pass "logging is none/panic before any password is sent" || { fail "logging is none/panic before step 0" "refusing to send passwords; $(describe_setting log_statement); $(describe_setting log_min_error_statement)"; finish; }
  # The audit's two views must exist and be READABLE before any password exists. The extension is per database (a preloaded library does not create the views); the
  # rehearsal's proven path is CREATE EXTENSION IF NOT EXISTS pg_stat_statements as the master in this same database (master.env, database postgres).
  pgss_ensure_views probe_sql
  [ "$PGSS_SETUP_VERDICT" = ready ] && pass "pg_stat_statements and pg_stat_statements_info exist and are readable in the audit database before any password-bearing SQL"     || { fail "pg_stat_statements setup ($PGSS_SETUP_VERDICT)" "refusing to send passwords; $PGSS_SETUP_DETAIL"; finish; }
  probe_setting pg_stat_statements.track_utility probe_sql
  if [ "$PROBE_KIND" = value ] && [ "$PROBE_VALUE" = off ]; then pass "pg_stat_statements.track_utility is off server-wide before any password-bearing SQL"
  else fail "pg_stat_statements.track_utility is off before password SQL" "refusing to send passwords; $(describe_setting pg_stat_statements.track_utility)"; finish; fi
  # the baseline (eviction counter, statistics-reset time) is read here too, still before any password exists; kept in memory, never in a file
  pgss_snapshot probe_sql
  { [ "$PGSS_SNAP_VERDICT" = ok ] && [[ "$PGSS_SNAP_DEALLOC" =~ ^[0-9]+$ ]] && [[ "$PGSS_SNAP_RESET" =~ ^([0-9]+|none)$ ]]; }     && pass "pg_stat_statements baseline read before any password: evictions=$PGSS_SNAP_DEALLOC, stats_reset=$PGSS_SNAP_RESET"     || { fail "pg_stat_statements baseline" "refusing to send passwords; query $PGSS_SNAP_VERDICT, evictions=$PGSS_SNAP_DEALLOC, stats_reset=$PGSS_SNAP_RESET"; finish; }
  PGSS_B_DEALLOC="$PGSS_SNAP_DEALLOC"; PGSS_B_RESET="$PGSS_SNAP_RESET"

  local s; for s in mig_pw app_pw maint_pw; do rand > "$H/sec/$s"; done
  openssl rand -base64 32 > "$H/sec/pkce"; openssl rand -base64 32 > "$H/sec/csrf"
  echo "CANARY-$(openssl rand -hex 12)" > "$H/sec/canary"   # the fifth value pgss_audit probes for (app, maint, migrator, master, canary); a missing one makes the audit fail closed
  chmod 644 "$H/sec/"*
  PROBE_SECRET_FILES=("$H"/sec/*)   # probe-lib withholds any error line that contains one of these values (a secret can appear in the FIRST line of a SQL error)
  conn_env "$H/mig.env" hrpayroll hrpayroll_migrator mig_pw; conn_env "$H/app.env" hrpayroll hrpayroll_app app_pw; conn_env "$H/maint.env" hrpayroll hrpayroll_maint maint_pw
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
  local S0=${PIPESTATUS[1]}
  if grep -q '^REFUSED: pg_stat_statements.track_utility' "$H/out/step0.log"; then fail "step 0 refused: track_utility=off could not be verified in the session; the migration password was NOT sent"; finish; fi
  [ "$S0" -eq 0 ] && pass "step 0: track_utility=off verified in the session, then migration role and database created" || { fail "step 0 role and database" "see /run/hrp/out/step0.log"; finish; }
  # the throwaway canary goes through the same guarded path as step 0, so the audit proves THIS statement shape is not stored (it is dropped at once)
  { pgss_guard_sql; cat <<'SQL'
\set cv `cat /sec/canary`
CREATE ROLE canary_probe LOGIN PASSWORD :'cv';
DROP ROLE canary_probe;
SQL
  } | dpsql "$H/master.env" -v ON_ERROR_STOP=1 -q -d postgres -f - > "$H/out/canary.log" 2>&1 && pass "canary statement sent through the guarded session (throwaway role, dropped)" || { fail "canary statement" "see /run/hrp/out/canary.log"; finish; }
  dpsql "$H/master.env" -v ON_ERROR_STOP=1 -q -d postgres -c "GRANT SET ON PARAMETER log_min_error_statement, log_error_verbosity, log_statement, log_min_duration_statement TO hrpayroll_migrator" > "$H/out/grant.log" 2>&1 \
    && pass "GRANT SET ON PARAMETER accepted by RDS" || { fail "GRANT SET ON PARAMETER refused: migrate would fail closed" "$(head -1 "$H/out/grant.log" | cut -c1-160)"; finish; }

  local common=("HOSTED_DB_HOST=$DB_HOST" "HOSTED_DB_NAME=hrpayroll" "HOSTED_DB_CA_DIR=$CADIR")
  mkenv "$H/migrate.env" "${common[@]}" "HOSTED_MIGRATION_USER=hrpayroll_migrator" "HOSTED_MIGRATION_PASSWORD=$(sec mig_pw)" "APP_DB_PASSWORD=$(sec app_pw)"
  dc --env-file "$H/migrate.env" --profile setup run --rm migrate > "$H/out/migrate.log" 2>&1; local rc=$?
  [ $rc -eq 0 ] && grep -q 'migrate: done' "$H/out/migrate.log" && pass "migrate: runtime role provisioned and Flyway applied (exit 0)" || { fail "migrate" "exit=$rc; see /run/hrp/out/migrate.log"; finish; }
  local ok total max
  IFS=, read -r ok total max <<<"$(dpsql "$H/mig.env" -Atq -F, -c "select count(*) filter (where success), count(*), coalesce(max(version::int) filter (where version ~ '^[0-9]+\$'),0) from flyway_schema_history" 2>/dev/null)"
  [ "${ok:-x}" = "${total:-y}" ] && [ "${max:-0}" -ge 18 ] && pass "flyway_schema_history: $ok rows, all success, highest version V$max" || fail "flyway_schema_history" "ok=$ok total=$total max=$max"
  if [ "${REHEARSAL:-no}" = yes ]; then   # the isolated synthetic rehearsal: the marker is written with the MIGRATION role; the runtime role can only read it (V22)
    : "${REHEARSAL_RUN_ID:?}" "${DEADLINE_EPOCH:?}"
    printf '%s\n' "insert into rehearsal_marker (id, run_id, created_at, expires_at) values (1, :'rid', now(), least(now() + interval '24 hours', to_timestamp(:'dl'))) on conflict (id) do nothing" \
      | dpsql "$H/mig.env" -v ON_ERROR_STOP=1 -q -v "rid=$REHEARSAL_RUN_ID" -v "dl=$DEADLINE_EPOCH" -f - > "$H/out/marker.log" 2>&1 || fail "rehearsal marker insert" "see /run/hrp/out/marker.log"
    [ "$(dpsql "$H/mig.env" -Atq -c "select run_id from rehearsal_marker where id = 1" 2>/dev/null)" = "$REHEARSAL_RUN_ID" ] \
      && pass "rehearsal marker for this run exists (expires at the earlier of 24 h and the teardown deadline)" || fail "rehearsal marker" "the marker is missing or names another run"
    [ "$(dpsql "$H/mig.env" -Atq -c "select has_table_privilege('hrpayroll_app','rehearsal_marker','SELECT')::text || has_table_privilege('hrpayroll_app','rehearsal_marker','INSERT')::text || has_table_privilege('hrpayroll_app','rehearsal_marker','UPDATE')::text || has_table_privilege('hrpayroll_app','rehearsal_marker','DELETE')::text" 2>/dev/null)" = truefalsefalsefalse ] \
      && pass "the runtime role can read the rehearsal marker and cannot write it" || fail "runtime role privileges on rehearsal_marker"
  fi
  mkenv "$H/maintprov.env" "${common[@]}" "HOSTED_MIGRATION_USER=hrpayroll_migrator" "HOSTED_MIGRATION_PASSWORD=$(sec mig_pw)" "MAINT_DB_PASSWORD=$(sec maint_pw)"
  dc --env-file "$H/maintprov.env" --profile setup run --rm provision-maintenance > "$H/out/provmaint.log" 2>&1 && pass "provision-maintenance: hrpayroll_maint login and CONNECT" || fail "provision-maintenance" "see /run/hrp/out/provmaint.log"
  [ "$(dpsql "$H/mig.env" -Atq -F, -c "select rolname,rolsuper,rolcreaterole,rolcreatedb,rolreplication,rolbypassrls,rolcanlogin from pg_roles where rolname in ('hrpayroll_app','hrpayroll_maint') order by 1" 2>/dev/null | tr '\n' ';')" = "hrpayroll_app,f,f,f,f,f,t;hrpayroll_maint,f,f,f,f,f,t;" ] \
    && pass "runtime and maintenance roles: login, no superuser/createrole/createdb/replication/bypassrls" || fail "role attributes"
  local who; for who in app maint; do [ "$(dpsql "$H/$who.env" -Atq -c "select current_user" 2>/dev/null)" = "hrpayroll_$who" ] && pass "hrpayroll_$who logs in over verify-full" || fail "hrpayroll_$who login"; done
  # DECISION 7 of the plan (owner): record what is true, change nothing.
  dpsql "$H/maint.env" -Atq -d postgres -c "select 1" >/dev/null 2>&1 && info "DECISION hrpayroll_maint CAN connect to the default postgres database (inherited PUBLIC CONNECT); accepted or revoked per the owner's recorded choice" || info "hrpayroll_maint cannot connect to the default postgres database"

  mkenv "$H/operator.env" "${common[@]}" "APP_DB_PASSWORD=$(sec app_pw)" "APP_HOSTED_ISSUER=$COGNITO_ISSUER" "APP_HOSTED_OPERATOR_EVIDENCE_CODES=EVD_DEMO" "APP_HOSTED_OPERATOR_COMMAND=provision-admin" \
    "APP_HOSTED_OPERATOR_SUBJECT=$ADMIN_SUB" "APP_HOSTED_OPERATOR_ADMIN_EMAIL=${ADMIN_EMAIL:-admin@example.invalid}" "APP_HOSTED_OPERATOR_DISPLAY_NAME=Administrator" "APP_HOSTED_OPERATOR_LABEL=hosted-demo" \
    "APP_HOSTED_OPERATOR_EVIDENCE_CODE=EVD_DEMO" "APP_HOSTED_OPERATOR_ATTESTATION_REFERENCE=DEMO-RUN" "APP_HOSTED_OPERATOR_CONFIRMED=true"
  dc --env-file "$H/operator.env" --profile ops run --rm operator > "$H/out/operator1.log" 2>&1
  dc --env-file "$H/operator.env" --profile ops run --rm operator > "$H/out/operator2.log" 2>&1
  local L1 L2; L1="$(grep -oE 'command=[a-z-]+ (result=[A-Z_]+|refused reason=[A-Z_]+)' "$H/out/operator1.log" | head -1)"; L2="$(grep -oE 'command=[a-z-]+ (result=[A-Z_]+|refused reason=[A-Z_]+)' "$H/out/operator2.log" | head -1)"
  case "$L1" in *result=CREATED*) pass "operator provision-admin: $L1";; *) fail "operator provision-admin (first run)" "${L1:-no result line}";; esac
  case "$L2" in *result=NO_CHANGE*) pass "operator provision-admin repeat: $L2";; *) fail "operator provision-admin (repeat)" "${L2:-no result line}";; esac
  mkenv "$H/cleanup.env" "${common[@]}" "MAINT_DB_PASSWORD=$(sec maint_pw)"
  dc --env-file "$H/cleanup.env" --profile ops run --rm cleanup > "$H/out/cleanup.log" 2>&1 && grep -q 'complete=true' "$H/out/cleanup.log" && pass "cleanup as hrpayroll_maint: complete=true (expect zero rows in a young demo)" || fail "cleanup as hrpayroll_maint"

  # password retention: counts only. pg_stat_statements must hold no password; container output must hold none.
  pgss_audit probe_sql "$(cat "$H/step0.epoch")" "${PGSS_B_DEALLOC:-missing}" "${PGSS_B_RESET:-missing}"
  case "$PGSS_VERDICT" in ok) pass "pg_stat_statements holds no migration, runtime, maintenance or master password ($PGSS_DETAIL)";; leak) fail "pg_stat_statements" "a password-bearing statement is stored: $PGSS_DETAIL";; *) fail "pg_stat_statements INCONCLUSIVE ($PGSS_VERDICT)" "$PGSS_DETAIL";; esac
  local c n; for s in master_pw mig_pw app_pw maint_pw canary; do
    n="$(cat "$H/out/"*.log 2>/dev/null | grep -cF -f "$H/sec/$s")"; [ "$n" = 0 ] && pass "container output: no occurrence of $s (count 0)" || fail "container output: $s" "count=$n"
  done

  # the two files that stay: the stack's environment and the cleanup's. Everything else is destroyed.
  local rehearsal_kv=(); [ "${REHEARSAL:-no}" != yes ] || rehearsal_kv=("HOSTED_PROFILES=hosted,rehearsal" "APP_REHEARSAL_RUN_ID=$REHEARSAL_RUN_ID" "APP_REHEARSAL_TIME_ENABLED=true" "APP_REHEARSAL_TIME_OFFSET=PT0S")
  local explain_out explain_kv=() line
  explain_out="$(explanation_kv)" || { fail "the explanation settings are invalid (region or model id)"; finish; }
  while IFS= read -r line; do [ -z "$line" ] || explain_kv+=("$line"); done <<<"$explain_out"
  local review_out
  review_out="$(review_kv)" || { fail "the review planner needs EXPLANATIONS=bedrock-mantle"; finish; }
  [ -z "$review_out" ] || explain_kv+=("$review_out")
  local invite_out invite_kv=()
  invite_out="$(invitation_kv)" || { fail "the invitation settings are invalid (pool, region or validity)"; finish; }
  while IFS= read -r line; do [ -z "$line" ] || invite_kv+=("$line"); done <<<"$invite_out"
  mkenv "$E/stack.env" "${common[@]}" ${rehearsal_kv[@]+"${rehearsal_kv[@]}"} ${explain_kv[@]+"${explain_kv[@]}"} ${invite_kv[@]+"${invite_kv[@]}"} "APP_DB_PASSWORD=$(sec app_pw)" "APP_HOSTED_ISSUER=$COGNITO_ISSUER" "APP_HOSTED_CLIENT_ID=$COGNITO_CLIENT_ID" "APP_HOSTED_CLIENT_SECRET=$COGNITO_CLIENT_SECRET" \
    "APP_HOSTED_APP_ORIGIN=https://$DEMO_HOST" "APP_HOSTED_REDIRECT_URI=https://$DEMO_HOST/api/auth/hosted/callback" "APP_HOSTED_SIGNED_OUT_URI=https://$DEMO_HOST/login" \
    "APP_HOSTED_AUTHORIZE_ENDPOINT=https://$COGNITO_DOMAIN_HOST/oauth2/authorize" "APP_HOSTED_TOKEN_ENDPOINT=https://$COGNITO_DOMAIN_HOST/oauth2/token" \
    "APP_HOSTED_REVOCATION_ENDPOINT=https://$COGNITO_DOMAIN_HOST/oauth2/revoke" "APP_HOSTED_LOGOUT_ENDPOINT=https://$COGNITO_DOMAIN_HOST/logout" \
    "APP_HOSTED_DISCOVERY_URI=$COGNITO_ISSUER/.well-known/openid-configuration" "APP_HOSTED_JWKS_URI=$COGNITO_ISSUER/.well-known/jwks.json" \
    "APP_HOSTED_PKCE_KEY=$(sec pkce)" "APP_HOSTED_CSRF_KEY=$(sec csrf)" "HOSTED_TLS_DIR=$E/tls" "HOSTED_PUBLISH=0.0.0.0:443" "$(documents_worker_kv)"
  cp "$H/cleanup.env" "$E/cleanup.env"; chmod 600 "$E/stack.env" "$E/cleanup.env"
  # Remove by NAME, then count what is left by place. Counting everything (not only the names removed above) keeps this fail-closed: a file nobody listed is reported.
  # run.env holds ids and names only, but it sits in /run/hrp as an *.env file and every stage downloads it again, so it is removed here too.
  rm -f "$H/sec/"* "$H/migrate.env" "$H/maintprov.env" "$H/operator.env" "$H/mig.env" "$H/app.env" "$H/maint.env" "$H/master.env" "$H/cleanup.env" "$H/cognito.env" "$H/run.env" "$H/tmp-"*.env \
        "$H/step0.epoch" "$H/db_ip" "$H/out/"*
  local n_sec n_env n_out n_other
  n_sec="$(find "$H/sec" -maxdepth 1 -type f 2>/dev/null | wc -l)"; n_env="$(find "$H" -maxdepth 1 -type f -name '*.env' 2>/dev/null | wc -l)"
  n_out="$(find "$H/out" -maxdepth 1 -type f 2>/dev/null | wc -l)"; n_other="$(find "$H" -maxdepth 1 -type f ! -name '*.env' ! -name 'report-*.txt' 2>/dev/null | wc -l)"
  local leftovers=$((n_sec + n_env + n_out + n_other))
  [ "$leftovers" -eq 0 ] && pass "password retention: no secret file remains in /run/hrp (the migration and master credentials are gone)" \
    || fail "password retention" "files left in /run/hrp by place: sec=$((n_sec)) env=$((n_env)) out=$((n_out)) other=$((n_other)); names and contents are not printed"
  { [ "$(stat -c %a "$E/stack.env")" = 600 ] && [ "$(stat -c %a "$E/cleanup.env")" = 600 ]; } && pass "retained: only $E/stack.env and $E/cleanup.env, mode 600" || fail "retained files mode"
  [ "$(grep -c '^HOSTED_MIGRATION_PASSWORD' "$E/stack.env" "$E/cleanup.env" | awk -F: '{s+=$2} END{print s+0}')" = 0 ] && pass "retained files hold no migration password variable" || fail "retained files hold a migration password variable"
}

stage_up() {
  [ -f "$E/stack.env" ] && [ -s "$E/tls/fullchain.pem" ] && [ -s "$E/tls/privkey.pem" ] || { fail "stack.env or the certificate is missing (run provision and the certificate stage first)"; finish; }
  mountpoint -q "$DOCS" || { fail "payslip data volume is not mounted"; finish; }
  [ "$(stat -c %a "$OPT/hosted/proxy.conf" 2>/dev/null)" = 644 ] && [ "$(stat -c %a "$E/tls/privkey.pem" 2>/dev/null)" = 640 ] && pass "before up: proxy.conf is mode 644 and the TLS private key is mode 640" || { fail "before up: proxy.conf must be 644 and privkey.pem 640" "the non-root proxy would fail to start, or the key is too open"; finish; }
  if [ "${REHEARSAL:-no}" = yes ]; then   # a rehearsal run is aimed BEFORE its first boot: no rehearsal backend ever starts on the placeholder offset
    [ -n "${REHEARSAL_TARGET:-}" ] || { fail "a rehearsal run needs REHEARSAL_TARGET at the up stage (for example 2026-01-30T19:00:00+08:00), so the first boot is already aimed"; finish; }
    rehearsal_set_target; pass "rehearsal clock aimed at $REHEARSAL_TARGET before the first boot"
  fi
  dc --env-file "$E/stack.env" up -d --no-build --wait > "$H/out/up.log" 2>&1 && pass "stack up and healthy (backend, frontend, proxy)" || { fail "docker compose up" "$(tail -3 "$H/out/up.log" | tr '\n' ' ' | cut -c1-200)"; finish; }
  local cacert=(); [ -s "$E/local-ca.pem" ] && cacert=(--cacert "$E/local-ca.pem")   # local-ca: verify against the demo CA; the host name is still verified
  local code; code="$(curl -sS "${cacert[@]}" --resolve "$DEMO_HOST:443:127.0.0.1" -o /dev/null -w '%{http_code}' --max-time 20 "https://$DEMO_HOST/" 2>"$H/out/curl.err")"
  [ "$code" = 200 ] && pass "https://$DEMO_HOST/ answers 200 from the host with the certificate and host name VERIFIED (default trust store or the demo CA certificate; never -k)" || fail "local HTTPS check" "status '$code'; $(head -c 160 "$H/out/curl.err")"
  [ "$(ss -ltn 2>/dev/null | grep -c ':80 ')" = 0 ] && pass "nothing listens on port 80" || fail "something listens on port 80"
  info "memory: $(free -m | awk '/Mem:/{print $7" MiB available of "$2" MiB"}'); backend container: $(docker stats --no-stream --format '{{.MemUsage}}' hrpayroll-hosted-backend-1 2>/dev/null | cut -c1-40)"
}

stage_quiesce() { dc --env-file "$E/stack.env" stop backend >/dev/null 2>&1 && sync && pass "backend stopped and filesystem synced (no writer to the payslip volume or the database)" || fail "quiesce"; }
stage_resume()  { dc --env-file "$E/stack.env" start backend >/dev/null 2>&1 && pass "backend started" || fail "resume"; }

stage_verify_payslips() {
  mkenv "$H/app.env" "PGHOST=$DB_HOST" "PGPORT=5432" "PGUSER=hrpayroll_app" "PGPASSWORD=$(grep '^APP_DB_PASSWORD=' "$E/stack.env" | cut -d= -f2-)" "PGDATABASE=hrpayroll" "PGSSLMODE=verify-full" "PGSSLROOTCERT=/dbca/ca.pem"
  dpsql "$H/app.env" -Atq -F' ' -c "$ROWS_SQL" > "$H/rows.txt" 2>"$H/out/rows.err" || { fail "reading payslip rows as hrpayroll_app" "$(head -c 160 "$H/out/rows.err")"; rm -f "$H/app.env"; finish; }
  rm -f "$H/app.env"
  local line; line="$(verify_payslips "$H/rows.txt" "$DOCS")"; local rc=$?
  info "$line"
  [ $rc -eq 0 ] && pass "every READY payslip row has a file with the stored size and SHA-256" || fail "payslip files do not match their rows" "see the counts above"
  rm -f "$H/rows.txt"
}

# link-officer: the operator command for the Officer's Cognito subject. The subject arrives in the private bucket object secrets/officer.env (deleted by the driver), is held
# only in a tmpfs env file and never printed. Run twice: CREATED, then NO_CHANGE. A refusal prints its reason code only.
stage_link_officer() {
  [ -f "$E/stack.env" ] || { fail "stack.env is missing (run provision first)"; finish; }
  aws s3 cp "s3://$BUCKET/secrets/officer.env" "$H/officer.env" --region "$REGION" --only-show-errors 2>/dev/null || { fail "secrets/officer.env is not in the bucket (run 25-accounts.sh)"; finish; }
  local osub; osub="$(grep '^OFFICER_SUB=' "$H/officer.env" | cut -d= -f2-)"; rm -f "$H/officer.env"
  [[ "$osub" =~ ^[0-9a-f-]{36}$ ]] || { fail "the Officer subject in secrets/officer.env is not in the expected format"; finish; }
  mkenv "$H/operator.env" "APP_HOSTED_OPERATOR_EVIDENCE_CODES=EVD_DEMO" "APP_HOSTED_OPERATOR_COMMAND=link-officer" "APP_HOSTED_OPERATOR_SUBJECT=$osub" "APP_HOSTED_OPERATOR_LABEL=hosted-demo" \
    "APP_HOSTED_OPERATOR_EVIDENCE_CODE=EVD_DEMO" "APP_HOSTED_OPERATOR_ATTESTATION_REFERENCE=DEMO-RUN" "APP_HOSTED_OPERATOR_CONFIRMED=true"
  grep -E '^(HOSTED_DB_HOST|HOSTED_DB_NAME|HOSTED_DB_CA_DIR|APP_DB_PASSWORD|APP_HOSTED_ISSUER)=' "$E/stack.env" >> "$H/operator.env"
  unset osub
  dc --env-file "$H/operator.env" --profile ops run --rm operator > "$H/out/operator1.log" 2>&1
  local L1 L2 pat='command=[a-z-]+ (result=[A-Z_]+|refused reason=[A-Z_]+)'
  L1="$(grep -oE "$pat" "$H/out/operator1.log" | head -1)"
  case "$L1" in
    *result=CREATED*|*result=NO_CHANGE*)
      pass "operator link-officer: $L1"
      dc --env-file "$H/operator.env" --profile ops run --rm operator > "$H/out/operator2.log" 2>&1
      L2="$(grep -oE "$pat" "$H/out/operator2.log" | head -1)"
      case "$L2" in *result=NO_CHANGE*) pass "operator link-officer repeat: $L2" ;; *) fail "operator link-officer (repeat)" "${L2:-no result line}" ;; esac ;;
    *OFFICER_ACCOUNT_MISSING*) fail "operator link-officer: $L1" "the Admin must create the Payroll Officer in the Employees screen first; then run this stage again (it is safe to repeat)" ;;
    *) fail "operator link-officer" "${L1:-no result line}; the stage is safe to repeat" ;;
  esac
  rm -f "$H/operator.env" "$H/out/"*
}

# rehearsal-clock: aim the rehearsal runtime's business clock at an instant by restarting the backend with a new offset (business = real + offset, advancing). Only for a run launched
# with REHEARSAL=yes. The application itself re-validates the database marker at start and records both clocks (REHEARSAL_CLOCK_STARTED / REHEARSAL_CLOCK_ADVANCED).
rehearsal_offset() { # target-iso now-epoch -> an ISO-8601 duration on stdout; 1 = not an ISO instant, 2 = more than 400 days away
  local target="$1" now="$2" t d abs
  [[ "$target" =~ ^20[0-9]{2}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(Z|[+-][0-9]{2}:[0-9]{2})$ ]] || return 1
  t="$(date -d "$target" +%s 2>/dev/null)" || return 1
  d=$((t - now)); abs=${d#-}
  [ "$abs" -le $((400 * 86400)) ] || return 2
  if [ "$d" -lt 0 ]; then printf -- '-PT%dS' "$abs"; else printf 'PT%dS' "$d"; fi
}
# Writes the offset for REHEARSAL_TARGET into stack.env (never starts anything). Shared by `up` (so the FIRST rehearsal boot is already aimed) and `rehearsal-clock`.
rehearsal_set_target() {
  [ "${REHEARSAL:-no}" = yes ] || { fail "this run was not launched with REHEARSAL=yes"; finish; }
  [ -f "$E/stack.env" ] && grep -q '^APP_REHEARSAL_TIME_ENABLED=true$' "$E/stack.env" || { fail "stack.env has no rehearsal settings (run provision first)"; finish; }
  local off rc=0; off="$(rehearsal_offset "${REHEARSAL_TARGET:-}" "$(date +%s)")" || rc=$?
  [ "$rc" -eq 0 ] || { fail "REHEARSAL_TARGET is not an ISO-8601 instant (for example 2026-01-30T19:00:00+08:00) within 400 days of now" "code $rc"; finish; }
  sed -i "s/^APP_REHEARSAL_TIME_OFFSET=.*/APP_REHEARSAL_TIME_OFFSET=$off/" "$E/stack.env"
}
stage_rehearsal_clock() {
  rehearsal_set_target
  dc --env-file "$E/stack.env" up -d --no-build --force-recreate --wait backend > "$H/out/rehearsal.log" 2>&1 \
    && pass "backend restarted with the rehearsal business clock aimed at $REHEARSAL_TARGET (it refuses to start if the marker is missing, for another run, or expired)" \
    || fail "backend restart for the rehearsal clock" "$(tail -3 "$H/out/rehearsal.log" | tr '\n' ' ' | cut -c1-200)"
  rm -f "$H/out/rehearsal.log"
}

# employee-account: the application account id of one Employee (a UUID, not a secret). The Admin needs it for POST /api/identity-links; no screen shows it.
stage_employee_account() {
  [[ "${EMPLOYEE_NO:-}" =~ ^[A-Z0-9-]{3,20}$ ]] || { fail "EMPLOYEE_NO is not a valid employee number"; finish; }
  mkenv "$H/app.env" "PGHOST=$DB_HOST" "PGPORT=5432" "PGUSER=hrpayroll_app" "PGPASSWORD=$(grep '^APP_DB_PASSWORD=' "$E/stack.env" | cut -d= -f2-)" "PGDATABASE=hrpayroll" "PGSSLMODE=verify-full" "PGSSLROOTCERT=/dbca/ca.pem"
  local id
  id="$(printf '%s\n' "select ui.id from user_identity ui join employee e on e.id = ui.employee_id where ui.role = 'EMPLOYEE' and ui.active and e.employee_no = :'no'" \
        | dpsql "$H/app.env" -Atq -v ON_ERROR_STOP=1 -v "no=$EMPLOYEE_NO" -f - 2>"$H/out/acct.err")" || { fail "reading the account as hrpayroll_app" "$(head -c 160 "$H/out/acct.err")"; rm -f "$H/app.env"; finish; }
  rm -f "$H/app.env" "$H/out/acct.err"
  [[ "$id" =~ ^[0-9a-f-]{36}$ ]] && { pass "found the active Employee account for $EMPLOYEE_NO"; info "account-id $id"; } || fail "no active Employee account for $EMPLOYEE_NO" "create the employee in the Employees screen first (an Admin or Officer record is not an Employee account)"
}

case "$STAGE" in
  prep) stage_prep ;; cert-install) aws s3 cp "s3://$BUCKET/secrets/tls/fullchain.pem" "$H/fullchain.pem" --region "$REGION" --only-show-errors && aws s3 cp "s3://$BUCKET/secrets/tls/privkey.pem" "$H/privkey.pem" --region "$REGION" --only-show-errors \
      && install_cert "$H/fullchain.pem" "$H/privkey.pem"; rm -f "$H/fullchain.pem" "$H/privkey.pem"
    if [ "${LOCAL_CA:-}" = yes ]; then   # local-ca: the PUBLIC demo CA certificate only (the CA key never leaves the owner's PC); used by stage up to verify, never to skip verification
      aws s3 cp "s3://$BUCKET/secrets/tls/ca.pem" "$H/ca.pem" --region "$REGION" --only-show-errors && openssl x509 -in "$H/ca.pem" -noout 2>/dev/null         && ! grep -q 'PRIVATE KEY' "$H/ca.pem" && install -m 644 "$H/ca.pem" "$E/local-ca.pem" && pass "public demo CA certificate installed (no key)" || fail "demo CA certificate missing, unreadable or contains a key"
      rm -f "$H/ca.pem"
    fi ;;
  cert-http01)
    : "${CERTBOT_IMAGE:?}" "${ACME_EMAIL:?}"
    docker pull "$CERTBOT_IMAGE" >/dev/null 2>&1 || { fail "certbot image pull"; finish; }
    docker run --rm -p 80:80 -v "$E/letsencrypt:/etc/letsencrypt" "$CERTBOT_IMAGE" certonly --standalone --preferred-challenges http --non-interactive --agree-tos -m "$ACME_EMAIL" -d "$DEMO_HOST" > "$H/out/certbot.log" 2>&1 \
      && pass "certbot issued a certificate for $DEMO_HOST (HTTP-01)" || { fail "certbot HTTP-01" "$(tail -3 "$H/out/certbot.log" | tr '\n' ' ' | cut -c1-200)"; finish; }
    install_cert "$E/letsencrypt/live/$DEMO_HOST/fullchain.pem" "$E/letsencrypt/live/$DEMO_HOST/privkey.pem" ;;
  provision) stage_provision ;; up) stage_up ;; link-officer) stage_link_officer ;; rehearsal-clock) stage_rehearsal_clock ;; employee-account) stage_employee_account ;; quiesce) stage_quiesce ;; resume) stage_resume ;; verify-payslips) stage_verify_payslips ;;
  *) echo "unknown stage"; FAILED=1 ;;
esac
finish
