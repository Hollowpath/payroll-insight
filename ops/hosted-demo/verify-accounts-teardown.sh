#!/usr/bin/env bash
# TEARDOWN of the Cognito-only account verification made by verify-accounts.sh, with the check that it is gone. Independent of everything else: it needs the AWS CLI, the owner's credentials,
# EXPECTED_ACCOUNT_ID and the verify id. Idempotent and safe after a partial creation: it uses the IDs in state.env and, for anything not recorded, the deterministic pool name
# (hrp-demo-verify-<id>) and the domain attached to that pool. It touches Cognito only, and only the pool with that exact name. Re-run it until it prints "verification teardown complete".
# Before anything is deleted it asks Cognito for the pool's NAME and stops unless it is exactly this verification's name, whether the id came from state.env or from the name lookup;
# if the lookup itself fails it stops too. A domain it has to discover (the prefix was never recorded) is written to state.env BEFORE it is deleted, so a retry still verifies it.
# Order: domain (a pool cannot be deleted while it has one), branding, app client, user, pool, then the check, then the local private files.
# Usage: bash ops/hosted-demo/verify-accounts-teardown.sh <verify id>
# The private directory (the client secret and every stored token, authorization code and input file) is deleted ONLY after the pool, its domain and every user are confirmed gone;
# the report (outcomes and error classes only) is kept. Every user the plan created, including the plus-addressed controls, goes with the pool; the two known accounts are deleted first, by subject.
. "$(dirname "$0")/lib.sh"
if [ -z "${1:-}" ]; then
  echo "Give the verify id. Candidates on this machine:"; ls "$RUNS_DIR" 2>/dev/null | sed -n 's/^verify-//p' | grep -E '^v[0-9]{10}-[0-9a-f]{6}$' || echo "  (none)"
  die "usage: verify-accounts-teardown.sh <verify id>"
fi
VERIFY_ID="$1"; [[ "$VERIFY_ID" =~ ^v[0-9]{10}-[0-9a-f]{6}$ ]] || die "bad verify id '$VERIFY_ID' (expected vYYMMDDHHMM-xxxxxx)"
check_region_env; check_account
CUR_ACCOUNT="$ACCOUNT_ID"
NAME="$PROJECT-verify-$VERIFY_ID"; RUN_DIR="$RUNS_DIR/verify-$VERIFY_ID"; STATE="$RUN_DIR/state.env"
mkdir -p "$RUN_DIR"; chmod 700 "$RUN_DIR"
if [ -f "$STATE" ]; then load_state; else echo "NOTE no state.env: using the deterministic pool name only"; fi
[ "$ACCOUNT_ID" = "$CUR_ACCOUNT" ] || die "this verification was created in a different account; nothing was done"
ERRS=0; FAILS=0
GONE_RE='NotFound|does not exist|NoSuchEntity|ResourceNotFoundException|404'
try() { # description command...
  local d="$1"; shift
  if "$@" >/dev/null 2>"$RUN_DIR/last.err"; then echo "done  $d"
  elif grep -qE "$GONE_RE" "$RUN_DIR/last.err"; then echo "gone  $d"
  else echo "FAIL  $d: $(head -c 300 "$RUN_DIR/last.err" | tr '\n' ' ')"; ERRS=$((ERRS+1)); return 1; fi
}
gone() { # description command...   pass = the API says not found, or a listing is empty
  local d="$1" out; shift
  if out="$("$@" 2>"$RUN_DIR/last.err")"; then
    case "$out" in ""|None) echo "PASS $d";; *) echo "FAIL $d still present: $out"; FAILS=$((FAILS+1));; esac
  elif grep -qE "$GONE_RE" "$RUN_DIR/last.err"; then echo "PASS $d (not found)"
  else echo "FAIL $d: could not verify: $(head -c 200 "$RUN_DIR/last.err" | tr '\n' ' ')"; FAILS=$((FAILS+1)); fi
}

say "teardown of Cognito verification $VERIFY_ID in account ...${ACCOUNT_ID: -4}, $REGION (Cognito only; nothing else was created)"
POOL="${COGNITO_POOL_ID:-$(awsr cognito-idp list-user-pools --max-results 60 --query "UserPools[?Name=='$NAME'].Id | [0]" --output text 2>/dev/null | tr -d '\r')}"
if [ -z "$POOL" ] || [ "$POOL" = None ]; then echo "gone  no Cognito pool"; else
  [[ "$POOL" =~ ^ap-southeast-1_[A-Za-z0-9]+$ ]] || die "the pool id '$POOL' is not one in $REGION: nothing was done"
  # Whose pool is this? An id from state.env is only a claim: ask Cognito for its name, and delete nothing unless it is exactly this verification's name.
  POOL_ALREADY_GONE=0
  if PNAME="$(awsr cognito-idp describe-user-pool --user-pool-id "$POOL" --query UserPool.Name --output text 2>"$RUN_DIR/last.err")"; then
    PNAME="$(printf '%s' "$PNAME" | tr -d '\r')"
    [ "$PNAME" = "$NAME" ] || die "pool $POOL is named '$PNAME', not '$NAME': it is not this verification's pool. Nothing was deleted. Correct or remove COGNITO_POOL_ID in $STATE and re-run"
  elif grep -qE "$GONE_RE" "$RUN_DIR/last.err"; then echo "gone  user pool $POOL (already deleted)"; POOL_ALREADY_GONE=1
  else die "could not confirm which pool $POOL is, so nothing was deleted: $(head -c 300 "$RUN_DIR/last.err" | tr '\n' ' ')"; fi
  if [ "$POOL_ALREADY_GONE" = 0 ]; then
  DOM="${COGNITO_DOMAIN_PREFIX:-}"; POOL_DELETABLE=1
  if [ -z "$DOM" ]; then   # the prefix was never recorded (a stopped creation): ask Cognito which domain is attached to THIS pool; act only on a plain prefix
    DOM="$(awsr cognito-idp describe-user-pool --user-pool-id "$POOL" --query UserPool.Domain --output text 2>/dev/null | tr -d '\r')" || DOM=""
    [ "$DOM" != None ] || DOM=""
    if [ -n "$DOM" ] && ! [[ "$DOM" =~ ^[a-z0-9][a-z0-9-]{0,62}$ ]]; then echo "FAIL  the pool's domain '$DOM' is not a plain prefix: left for a person to look at"; ERRS=$((ERRS+1)); POOL_DELETABLE=0; DOM=""
    elif [ -n "$DOM" ]; then rec COGNITO_DOMAIN_PREFIX "$DOM"; fi   # recorded BEFORE it is deleted: the check below, and a retry after a failed delete, still know which domain to verify
  fi
  if [ -n "$DOM" ]; then try "domain $DOM" awsr cognito-idp delete-user-pool-domain --user-pool-id "$POOL" --domain "$DOM" || POOL_DELETABLE=0; fi
  [ -z "${COGNITO_BRANDING_ID:-}" ] || try "managed login branding" awsr cognito-idp delete-managed-login-branding --user-pool-id "$POOL" --managed-login-branding-id "$COGNITO_BRANDING_ID" || true
  [ -z "${COGNITO_CLIENT_ID:-}" ] || try "app client" awsr cognito-idp delete-user-pool-client --user-pool-id "$POOL" --client-id "$COGNITO_CLIENT_ID" || true
  [ -z "${MEMBER_SUB:-}" ] || try "member user" awsr cognito-idp admin-delete-user --user-pool-id "$POOL" --username "$MEMBER_SUB" || true
  [ -z "${ADMIN_SUB:-}" ] || try "administrator user" awsr cognito-idp admin-delete-user --user-pool-id "$POOL" --username "$ADMIN_SUB" || true
  if [ "$POOL_DELETABLE" = 1 ]; then try "user pool $POOL" awsr cognito-idp delete-user-pool --user-pool-id "$POOL" || true
  else echo "skip  user pool $POOL (a domain is still attached; fix the FAIL line above and re-run)"; fi
  fi
fi

say "check that it is gone"
[ -z "${COGNITO_POOL_ID:-}" ] || gone "user pool $COGNITO_POOL_ID" awsr cognito-idp describe-user-pool --user-pool-id "$COGNITO_POOL_ID" --query 'UserPool.Id' --output text
gone "any user pool named $NAME" awsr cognito-idp list-user-pools --max-results 60 --query "UserPools[?Name=='$NAME'].Id" --output text
[ -z "${COGNITO_DOMAIN_PREFIX:-}" ] || gone "domain $COGNITO_DOMAIN_PREFIX" awsr cognito-idp describe-user-pool-domain --domain "$COGNITO_DOMAIN_PREFIX" --query 'DomainDescription.UserPoolId' --output text

if [ "$ERRS" -eq 0 ] && [ "$FAILS" -eq 0 ]; then
  # the temporary password and the sign-in address, deleted only once the pool is confirmed gone (${RUN_DIR:?} stops the script rather than expand to a top-level path)
  rm -rf "${RUN_DIR:?}/private"
  if [ -e "$RUN_DIR/private" ]; then echo "FAIL the private directory is still there after deletion" >&2; exit 1; fi
  echo "verification teardown complete: the Cognito pool, domain, app client and every user are gone. The private files (client secret, tokens) are deleted; the report is kept at $RUN_DIR/report.txt. Nothing outside Cognito was created, so nothing else needs checking."
else
  echo "verification teardown NOT complete: $ERRS delete problem(s), $FAILS check failure(s). Re-run this script; the private files are kept until it passes." >&2; exit 1
fi
