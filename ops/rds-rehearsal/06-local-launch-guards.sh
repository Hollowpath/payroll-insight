#!/usr/bin/env bash
# LOCAL, OFFLINE, FREE: no AWS call and no database. Run it after 05-build-images.sh and before 10-create.sh.
# Question (A) of the TLS acceptance checks: do the hosted LAUNCH PATHS refuse a weaker database mode BEFORE they connect?
#   - the psql/Flyway one-shots (migrate, migrate flyway, provision-maintenance, provision-role) with DB_TLS_REQUIRED=true must refuse
#     anything but PGSSLMODE=verify-full plus a readable PGSSLROOTCERT, with the guard's message and with no connection attempt: the host
#     is a name that can never resolve, so any attempt would show a DNS/connection error instead of the guard's message;
#   - a control proves the check is not vacuous: the correct settings get PAST the guard and then fail at the connection (DNS) instead;
#   - the Compose file hard-codes verify-full for every JDBC consumer and for the one-shots (static check of the resolved model).
# Not claimed: the web, operator and cleanup applications have no startup refusal of their own for a weaker DB_URL; their launch path is
# the Compose file checked below. RDS is not involved here; its behaviour is stage "tls" of 20-checks.sh (question B).
. "$(dirname "$0")/lib.sh"
need docker; need openssl
IMG=hrpayroll-hosted-migrate:local
docker image inspect "$IMG" >/dev/null 2>&1 || die "build the image first: bash ops/rds-rehearsal/05-build-images.sh"
FAILS=0
pass() { echo "PASS $*"; }
bad()  { echo "FAIL $*"; FAILS=$((FAILS+1)); }
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/ca"; chmod 755 "$WORK" "$WORK/ca"
openssl req -x509 -newkey rsa:2048 -nodes -keyout "$(lp "$WORK/ca.key")" -out "$(lp "$WORK/ca/ca.pem")" -days 1 -subj "/CN=hrp-local-guard-test" >"$WORK/openssl.log" 2>&1 || { head -3 "$WORK/openssl.log"; die "could not generate the throwaway CA file"; }
chmod 644 "$WORK/ca/ca.pem"
HOST=guard-test.invalid
HARD="--read-only --cap-drop ALL --security-opt no-new-privileges --tmpfs /tmp"
CONN_RE='could not translate host name|could not connect|Connection (refused|timed out)|Name or service not known|UnknownHost|No address associated|Temporary failure in name resolution'

# run NAME ENTRY... : writes the combined output to $WORK/out and returns the container's exit code
run() { # envfile entrypoint-args...
  local ef="$1"; shift
  MSYS_NO_PATHCONV=1 docker run --rm $HARD --env-file "$(lp "$ef")" -v "$(lp "$WORK/ca"):/dbca:ro" "$@" > "$WORK/out" 2>&1 || return $?
}
mkenv() { local f="$WORK/$1.env"; shift; : > "$f"
  printf '%s\n' "POSTGRES_HOST=$HOST" "POSTGRES_DB=hrpayroll" "POSTGRES_USER=dummy_user" "POSTGRES_PASSWORD=dummy-not-a-secret" \
    "APP_DB_PASSWORD=dummy-not-a-secret-app" "MAINT_DB_PASSWORD=dummy-not-a-secret-maint" "DB_TLS_REQUIRED=true" "$@" > "$f"; echo "$f"; }

# the paths under test: label | docker arguments after the image
paths=("migrate (provision runtime role + Flyway)|$IMG" "migrate flyway|$IMG flyway" \
       "provision-maintenance|--entrypoint sh $IMG /usr/local/bin/provision-maintenance.sh" \
       "provision-role runtime|--entrypoint sh $IMG /usr/local/bin/provision-role.sh runtime")
# weaker settings: label | env lines
weak=("PGSSLMODE=prefer|PGSSLMODE=prefer PGSSLROOTCERT=/dbca/ca.pem" "PGSSLMODE=allow|PGSSLMODE=allow PGSSLROOTCERT=/dbca/ca.pem" \
      "PGSSLMODE=disable|PGSSLMODE=disable" "PGSSLMODE=require|PGSSLMODE=require PGSSLROOTCERT=/dbca/ca.pem" \
      "PGSSLMODE=verify-ca|PGSSLMODE=verify-ca PGSSLROOTCERT=/dbca/ca.pem" "no PGSSLMODE|PGSSLROOTCERT=/dbca/ca.pem" \
      "verify-full without a root certificate|PGSSLMODE=verify-full" "verify-full with an unreadable root certificate|PGSSLMODE=verify-full PGSSLROOTCERT=/dbca/missing.pem")

say "A1 weaker modes are refused before any connection (host $HOST can never resolve)"
for p in "${paths[@]}"; do
  plabel="${p%%|*}"; pargs="${p#*|}"
  for w in "${weak[@]}"; do
    wlabel="${w%%|*}"; wenv="${w#*|}"
    # shellcheck disable=SC2086
    ef="$(mkenv case $wenv)"
    rc=0; run "$ef" $pargs || rc=$?
    if [ "$rc" -ne 0 ] && grep -q 'DB_TLS_REQUIRED' "$WORK/out" && grep -q 'nothing was sent to the database' "$WORK/out" && ! grep -qiE "$CONN_RE" "$WORK/out"; then
      pass "$plabel refuses '$wlabel' before connecting"
    else bad "$plabel with '$wlabel' (exit $rc; guard message: $(grep -c DB_TLS_REQUIRED "$WORK/out"); connection error: $(grep -ciE "$CONN_RE" "$WORK/out"))"; fi
  done
done

say "A2 control: the correct settings get past the guard and fail only at the connection (so the checks above are not vacuous)"
for p in "${paths[@]}"; do
  plabel="${p%%|*}"; pargs="${p#*|}"
  # shellcheck disable=SC2086
  ef="$(mkenv control PGSSLMODE=verify-full PGSSLROOTCERT=/dbca/ca.pem)"
  rc=0; run "$ef" $pargs || rc=$?
  if [ "$rc" -ne 0 ] && ! grep -q 'DB_TLS_REQUIRED' "$WORK/out" && grep -qiE "$CONN_RE" "$WORK/out"; then pass "$plabel: verify-full + CA passes the guard, then fails at the connection (no such host)"
  else bad "$plabel control (exit $rc; guard message: $(grep -c DB_TLS_REQUIRED "$WORK/out"); connection error: $(grep -ciE "$CONN_RE" "$WORK/out"))"; fi
done

say "A3 the Compose file hard-codes verify-full for every hosted database consumer (static; resolved model)"
CFG="$(cd "$ROOT_DIR" && docker compose -f docker-compose.hosted.yml --profile setup --profile ops config 2>&1)" || { echo "$CFG" | head -5; bad "docker compose config failed"; CFG=""; }
if [ -n "$CFG" ]; then
  n="$(printf '%s\n' "$CFG" | grep -c 'DB_URL: jdbc:postgresql://')"
  v="$(printf '%s\n' "$CFG" | grep 'DB_URL: jdbc:postgresql://' | grep -c 'sslmode=verify-full&sslrootcert=/dbca/ca.pem')"
  { [ "$n" = 3 ] && [ "$v" = 3 ]; } && pass "backend, operator and cleanup all use sslmode=verify-full with the mounted CA ($v of $n)" || bad "JDBC URLs: $v of $n use verify-full (expected 3 of 3)"
  modes="$(printf '%s\n' "$CFG" | grep -o 'sslmode=[A-Za-z-]*' | sort -u | tr '\n' ' ')"
  [ "$modes" = "sslmode=verify-full " ] && pass "no other sslmode value appears in the resolved Compose model" || bad "other sslmode values present: $modes"
  for svc in migrate provision-maintenance; do
    blk="$(printf '%s\n' "$CFG" | awk -v s="  $svc:" '$0==s{f=1;next} /^  [a-z-]+:$/{f=0} f')"
    for kv in 'PGSSLMODE: verify-full' 'PGSSLROOTCERT: /dbca/ca.pem' 'DB_TLS_REQUIRED: "true"'; do
      printf '%s\n' "$blk" | grep -qF "$kv" && pass "$svc sets $kv" || bad "$svc does not set $kv"
    done
  done
fi
echo "NOTE the web, operator and cleanup applications do not refuse a weaker DB_URL themselves; the guarantee for them is the Compose file (A3)."

[ "$FAILS" -eq 0 ] && { say "launch-path guards verified offline (no AWS, no database)"; exit 0; }
die "$FAILS launch-path check(s) failed"
