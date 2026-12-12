#!/usr/bin/env bash
# LOCAL focused check of the hosted demo's link-officer and employee-account HOST STAGES (no AWS, nothing leaves this machine). It runs the REAL stage_link_officer()
# and stage_employee_account() and their real helpers from host-stages.sh against a disposable PostgreSQL 16 in Docker (image PG_IMAGE, default postgres:16-alpine,
# must exist locally; nothing is pulled). Only the edges are stand-ins: `dpsql` runs psql inside the container AS THE USER NAMED IN THE ENV FILE (hrpayroll_app, which
# has the runtime role's narrow privileges here), `dc` stands in for the one-shot operator container (it applies link-officer's documented rule to the database; the real
# command is covered by HostedProvisioningIT / HostedStartupIT), and `aws` serves the synthetic Officer subject. All values are synthetic and checked to be absent from
# every output. Run from Git Bash:  bash ops/hosted-demo/tests/test-link-stages-local.sh
set -u
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"; OPS="$HERE/.."; REH="$OPS/../rds-rehearsal"
HS="$OPS/host-stages.sh"; PG_IMAGE="${PG_IMAGE:-postgres:16-alpine}"
FAILS=0; PASSES=0
ok()  { PASSES=$((PASSES+1)); echo "PASS $*"; }
bad() { FAILS=$((FAILS+1)); echo "FAIL $*"; }
yes_() { if ( eval "$2" ); then ok "$1"; else bad "$1"; fi; }
command -v docker >/dev/null 2>&1 && docker image inspect "$PG_IMAGE" >/dev/null 2>&1 || { echo "SKIP: Docker or image $PG_IMAGE is not available locally (no pull is attempted)"; exit 0; }
W="$(mktemp -d)"; CT="hrp-link-$$"; cleanup() { docker rm -f "$CT" >/dev/null 2>&1; rm -rf "$W"; }; trap cleanup EXIT
wp() { command -v cygpath >/dev/null 2>&1 && cygpath -m "$1" || printf '%s' "$1"; }

docker run -d --name "$CT" -e POSTGRES_PASSWORD=synthetic-not-a-secret "$PG_IMAGE" >/dev/null || { echo "container did not start"; exit 1; }
for i in $(seq 1 60); do docker exec "$CT" pg_isready -h 127.0.0.1 -q && break; sleep 1; done
sleep 2
APP_PW="SYNTH-app-$(openssl rand -hex 12)"; OFFICER_SUB="$(cat /proc/sys/kernel/random/uuid 2>/dev/null || python -c 'import uuid;print(uuid.uuid4())')"
docker exec -i "$CT" psql -U postgres -v ON_ERROR_STOP=1 -q -v ap="$APP_PW" >/dev/null <<'SQL' || { echo "schema setup failed"; exit 1; }
CREATE ROLE hrpayroll_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD :'ap';
CREATE DATABASE hrpayroll;
\c hrpayroll
CREATE TABLE employee (id uuid PRIMARY KEY, employee_no text NOT NULL UNIQUE);
CREATE TABLE user_identity (id uuid PRIMARY KEY, email text NOT NULL, role text NOT NULL, employee_id uuid REFERENCES employee (id), active boolean NOT NULL DEFAULT true);
CREATE TABLE identity_link (id uuid PRIMARY KEY DEFAULT gen_random_uuid(), user_identity_id uuid NOT NULL REFERENCES user_identity (id), subject text NOT NULL, status text NOT NULL DEFAULT 'ACTIVE');
CREATE TABLE secret_owner_only (v text);
GRANT SELECT ON employee, user_identity TO hrpayroll_app;           -- the runtime role's narrow privileges (read), plus what the operator stand-in needs
GRANT SELECT, INSERT ON identity_link TO hrpayroll_app;
SQL
own() { docker exec -i "$CT" psql -U postgres -d hrpayroll -v ON_ERROR_STOP=1 -q -At "$@"; }

E1=11111111-1111-4111-8111-111111111111; U1=aaaaaaaa-1111-4111-8111-111111111111       # an Employee account, EMP-0002
E2=22222222-2222-4222-8222-222222222222; U2=bbbbbbbb-2222-4222-8222-222222222222       # an inactive Employee account, EMP-0003
E3=33333333-3333-4333-8333-333333333333; U3=cccccccc-3333-4333-8333-333333333333       # the Payroll Officer (an Officer account is not an Employee account), EMP-0004
own <<SQL
INSERT INTO employee VALUES ('$E1','EMP-0002'), ('$E2','EMP-0003'), ('$E3','EMP-0004');
INSERT INTO user_identity VALUES ('$U1','a@example.invalid','EMPLOYEE','$E1',true), ('$U2','b@example.invalid','EMPLOYEE','$E2',false);
SQL

# one stage run in a fresh /run/hrp-like tree, with the real functions evaluated from host-stages.sh
run_stage() { # label stage  [ENV=value ...]  -> OUT REPORT HD
  local label="$1" stage="$2"; shift 2; local c="$W/$label"; mkdir -p "$c/H/sec" "$c/H/out" "$c/E"
  HD="$c/H"; : > "$c/users"
  printf 'REGION=ap-southeast-1\nDB_ID=hrp-demo-x\nDB_HOST=db.synthetic.invalid\nBUCKET=b\nDEMO_HOST=hr-demo.test\nDEADLINE_EPOCH=%s\n' "$(( $(date +%s) + 7200 ))" > "$HD/run.env"
  printf 'HOSTED_DB_HOST=db.synthetic.invalid\nHOSTED_DB_NAME=hrpayroll\nHOSTED_DB_CA_DIR=/etc/hrp/dbca\nAPP_DB_PASSWORD=%s\nAPP_HOSTED_ISSUER=https://cognito-idp.ap-southeast-1.amazonaws.com/ap-southeast-1_SYNTH\nAPP_HOSTED_CLIENT_SECRET=SYNTH-client-%s\n' "$APP_PW" "$(openssl rand -hex 10)" > "$c/E/stack.env"
  local fn="$c/fns.sh"
  { awk '/^MIGIMG=/{f=1} /^install_cert\(\)/{f=0} f' "$HS"
    awk '/^stage_link_officer\(\) \{/{f=1} f{print} f&&/^}/{exit}' "$HS"; awk '/^stage_employee_account\(\) \{/{f=1} f{print} f&&/^}/{exit}' "$HS"; } > "$fn"
  grep -q '^stage_link_officer()' "$fn" && grep -q '^stage_employee_account()' "$fn" || { echo "could not extract the stages from $HS"; return 1; }
  (
    H="$HD"; E="$c/E"; OPT="$c/opt"; DOCS="$c/docs"; BUCKET=b; REGION=ap-southeast-1; DB_HOST=db.synthetic.invalid; DEMO_HOST=hr-demo.test; STAGE="$stage"; CADIR="$c/ca"
    . "$REH/probe-lib.sh"; . "$fn"
    for kv in "$@"; do export "$kv"; done
    dpsql() { local ef="$1"; shift; local u d; u="$(sed -n 's/^PGUSER=//p' "$ef")"; d="$(sed -n 's/^PGDATABASE=//p' "$ef")"; echo "$u" >> "$c/users"
      docker exec -i -e PGDATABASE="$d" "$CT" psql -U "$u" "$@"; }
    dc() { local ef="" a; while [ $# -gt 0 ]; do case "$1" in --env-file) ef="$2"; shift;; esac; shift; done
      local n=$(( $(cat "$c/opcalls" 2>/dev/null || echo 0) + 1 )); echo "$n" > "$c/opcalls"; cp "$ef" "$c/operator-env-$n"
      local v; v() { sed -n "s/^$1=//p" "$ef" | tail -1; }
      [ "$(v APP_HOSTED_OPERATOR_COMMAND)" = link-officer ] || { echo "command=unknown refused reason=UNKNOWN_COMMAND"; return 3; }
      local sub; sub="$(v APP_HOSTED_OPERATOR_SUBJECT)"
      local officer; officer="$(docker exec -i -e PGDATABASE=hrpayroll "$CT" psql -U hrpayroll_app -Atq -c "select id from user_identity where role='PAYROLL_OFFICER' and active and employee_id is not null limit 1")"
      [ -n "$officer" ] || { echo "command=link-officer refused reason=OFFICER_ACCOUNT_MISSING"; return 2; }
      if [ "$(docker exec -i -e PGDATABASE=hrpayroll "$CT" psql -U hrpayroll_app -Atq -c "select count(*) from identity_link where user_identity_id='$officer' and status='ACTIVE'")" -gt 0 ]; then echo "command=link-officer result=NO_CHANGE"
      else docker exec -i -e PGDATABASE=hrpayroll "$CT" psql -U hrpayroll_app -Atq -v ON_ERROR_STOP=1 -c "insert into identity_link (user_identity_id, subject) values ('$officer', '$sub')" >/dev/null; echo "command=link-officer result=CREATED"; fi; }
    aws() { case "$*" in *"secrets/officer.env"*"s3 cp"*|*"s3 cp"*"secrets/officer.env"*) [ "${NO_OBJECT:-}" = yes ] && return 1; printf 'OFFICER_SUB=%s\n' "${OFFICER_SUB_OVERRIDE:-$OFFICER_SUB}" > "$4";; esac; return 0; }
    "stage_$(echo "$stage" | tr - _)"; echo "STAGE-RETURNED"; echo "FAILED-FLAG=$FAILED"
  ) > "$c/out.txt" 2>&1
  OUT="$(cat "$c/out.txt")"; REPORT="$(cat "$HD/report-$stage.txt" 2>/dev/null)"; RC="$c"
}
secrets_leak() { printf '%s\n%s\n' "$OUT" "$REPORT" | grep -cF -e "$APP_PW" -e "$OFFICER_SUB" -e "SYNTH-client-"; }

echo "=== 1. employee-account (the lookup runs as hrpayroll_app against PostgreSQL 16)"
run_stage ea1 employee-account EMPLOYEE_NO=EMP-0002
yes_ "an active Employee account is found and its account id is the only INFO value" 'printf "%s\n" "$REPORT" | grep -q "^PASS found the active Employee account for EMP-0002" && printf "%s\n" "$REPORT" | grep -q "^INFO account-id $U1\$" && [ "$(printf "%s\n" "$REPORT" | grep -c "^FAIL")" = 0 ]'
yes_ "every database call of the stage was made as hrpayroll_app (never the owner or the master)" '[ -s "$RC/users" ] && [ "$(sort -u "$RC/users")" = hrpayroll_app ]'
yes_ "the app role's password and every other secret are absent from the output and the report" '[ "$(secrets_leak)" = 0 ]'
yes_ "the app.env with the password is removed; nothing but report files remains in /run/hrp apart from run.env" '[ ! -e "$HD/app.env" ] && [ "$(find "$HD" -maxdepth 1 -type f ! -name "report-*" ! -name run.env | wc -l)" = 0 ]'
run_stage ea2 employee-account EMPLOYEE_NO=EMP-0004
yes_ "an Officer or Admin record is not an Employee account: FAIL with the reason, and no account id is printed" 'printf "%s\n" "$REPORT" | grep -q "^FAIL no active Employee account for EMP-0004" && ! printf "%s\n" "$REPORT" | grep -q "account-id"'
run_stage ea3 employee-account EMPLOYEE_NO=EMP-0003
yes_ "an inactive Employee account is not returned" 'printf "%s\n" "$REPORT" | grep -q "^FAIL no active Employee account for EMP-0003"'
run_stage ea4 employee-account EMPLOYEE_NO=EMP-9999
yes_ "an unknown employee number fails and prints no id" 'printf "%s\n" "$REPORT" | grep -q "^FAIL no active Employee account for EMP-9999" && ! printf "%s\n" "$REPORT" | grep -q "account-id"'
run_stage ea5 employee-account "EMPLOYEE_NO=EMP-0002'; DROP TABLE employee; --"
yes_ "an unsafe value is refused before any database call, and the table is intact" 'printf "%s\n" "$REPORT" | grep -q "^FAIL EMPLOYEE_NO is not a valid employee number" && [ ! -s "$RC/users" ] && [ "$(own -c "select count(*) from employee")" = 3 ]'
own -c "REVOKE SELECT ON user_identity FROM hrpayroll_app"
run_stage ea6 employee-account EMPLOYEE_NO=EMP-0002
yes_ "negative control: without the runtime role's SELECT the lookup fails visibly (so the role really is what runs it)" 'printf "%s\n" "$REPORT" | grep -q "^FAIL reading the account as hrpayroll_app" && [ "$(secrets_leak)" = 0 ]'
own -c "GRANT SELECT ON user_identity TO hrpayroll_app"

echo "=== 2. link-officer: a missing Officer account, then a successful retry, then a no-op"
run_stage lo1 link-officer
yes_ "attempt 1 (the Admin has not created the Officer yet): FAIL with the instruction, no link written, and the operator ran once" 'printf "%s\n" "$REPORT" | grep -q "OFFICER_ACCOUNT_MISSING" && printf "%s\n" "$REPORT" | grep -q "create the Payroll Officer" && [ "$(own -c "select count(*) from identity_link")" = 0 ] && [ "$(cat "$RC/opcalls")" = 1 ]'
yes_ "the repeat run is skipped after a refusal, and the temporary env and subject files are gone" '[ ! -e "$HD/operator.env" ] && [ ! -e "$HD/officer.env" ] && [ -z "$(ls "$HD/out" 2>/dev/null)" ]'
yes_ "the subject and the password are absent from the output and the report" '[ "$(secrets_leak)" = 0 ]'
own <<SQL
INSERT INTO user_identity VALUES ('$U3','officer@example.invalid','PAYROLL_OFFICER','$E3',true);
SQL
run_stage lo2 link-officer
yes_ "attempt 2 (after the Admin created the Officer): PASS CREATED then NO_CHANGE, exactly one active link, for the staged subject" 'printf "%s\n" "$REPORT" | grep -q "^PASS operator link-officer: command=link-officer result=CREATED" && printf "%s\n" "$REPORT" | grep -q "^PASS operator link-officer repeat: command=link-officer result=NO_CHANGE" && [ "$(own -c "select count(*) from identity_link where status = '"'"'ACTIVE'"'"'")" = 1 ] && [ "$(own -c "select subject from identity_link")" = "$OFFICER_SUB" ] && [ "$(printf "%s\n" "$REPORT" | grep -c "^FAIL")" = 0 ]'
yes_ "the operator env held the command, the allowlisted evidence code, the issuer and the database settings from stack.env, and no Admin fields" 'f="$RC/operator-env-1"; grep -q "^APP_HOSTED_OPERATOR_COMMAND=link-officer\$" "$f" && grep -q "^APP_HOSTED_OPERATOR_EVIDENCE_CODES=EVD_DEMO\$" "$f" && grep -q "^APP_HOSTED_ISSUER=https://cognito-idp" "$f" && grep -q "^HOSTED_DB_HOST=db.synthetic.invalid\$" "$f" && grep -q "^APP_DB_PASSWORD=" "$f" && ! grep -q "ADMIN_EMAIL\|DISPLAY_NAME\|CLIENT_SECRET" "$f"'
yes_ "the subject reached the operator only through the env file, and nothing sensitive is in the output or the report" '[ "$(secrets_leak)" = 0 ] && grep -q "^APP_HOSTED_OPERATOR_SUBJECT=$OFFICER_SUB\$" "$RC/operator-env-1"'
yes_ "the temporary files are removed after the successful attempt too" '[ ! -e "$HD/operator.env" ] && [ ! -e "$HD/officer.env" ]'
run_stage lo3 link-officer
yes_ "a further attempt is a harmless no-op (NO_CHANGE twice, still one link)" 'printf "%s\n" "$REPORT" | grep -q "result=NO_CHANGE" && [ "$(printf "%s\n" "$REPORT" | grep -c "^FAIL")" = 0 ] && [ "$(own -c "select count(*) from identity_link")" = 1 ]'
run_stage lo4 link-officer NO_OBJECT=yes
yes_ "a missing bucket object fails clearly and starts no operator container" 'printf "%s\n" "$REPORT" | grep -q "^FAIL secrets/officer.env is not in the bucket" && [ ! -e "$RC/opcalls" ]'
run_stage lo5 link-officer OFFICER_SUB_OVERRIDE='not-a-uuid;touch'
yes_ "a malformed subject is refused before any operator container starts" 'printf "%s\n" "$REPORT" | grep -q "^FAIL the Officer subject in secrets/officer.env is not in the expected format" && [ ! -e "$RC/opcalls" ]'

echo; echo "link-officer / employee-account host-stage tests: $PASSES passed, $FAILS failed"
[ "$FAILS" -eq 0 ]
