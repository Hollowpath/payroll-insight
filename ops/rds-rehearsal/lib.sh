#!/usr/bin/env bash
# Shared helpers for the disposable RDS rehearsal (docs/rds-rehearsal-runbook.md). SOURCE this file; it makes no AWS call by itself.
# Pinned values come from the owner-approved plan (docs/rds-rehearsal-plan.md). Nothing here prints a credential.
set -euo pipefail
# Git Bash must not rewrite arguments such as "/aws/service/..." or "file://...".
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'

readonly REGION=ap-southeast-1
readonly ENGINE_VERSION=16.16
readonly DB_CLASS=db.t4g.micro
readonly DB_STORAGE_GIB=20
readonly PROJECT=hrp-rds-rehearsal
readonly CEILING_USD=2                 # authorization ceiling BEFORE credits
readonly HARD_LIMIT_SECONDS=21600      # six hours from the first resource
RUNNER_TYPE="${RUNNER_TYPE:-t3.micro}"
case "$RUNNER_TYPE" in t3.micro|t3.small) ;; *) echo "RUNNER_TYPE must be t3.micro or t3.small" >&2; exit 1;; esac

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$HERE/../.." && pwd)"
RUNS_DIR="${RDS_REHEARSAL_RUNS_DIR:-$ROOT_DIR/.local/rds-rehearsal}"   # override only for the offline tests
IMG_DIR="$RUNS_DIR/images"

# Every AWS call goes through this wrapper, so the region cannot drift.
awsr() { command aws --region "$REGION" --no-cli-pager "$@"; }

die()  { echo "ERROR: $*" >&2; exit 1; }
say()  { echo "== $*"; }
need() { command -v "$1" >/dev/null 2>&1 || die "missing tool: $1"; }

# file:// URL that works for a native Windows AWS CLI under Git Bash and for Linux/macOS.
fileurl() { if command -v cygpath >/dev/null 2>&1; then printf 'file://%s' "$(cygpath -m "$1")"; else printf 'file://%s' "$1"; fi; }

# Local path argument for a native Windows AWS CLI (MSYS path conversion is off, so convert here); unchanged on Linux/macOS.
lp() { if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s' "$1"; fi; }

# Refuse a region override that disagrees with the pinned region (the wrapper wins anyway; this makes a mix-up visible).
check_region_env() {
  for v in AWS_REGION AWS_DEFAULT_REGION; do
    if [ -n "${!v:-}" ] && [ "${!v}" != "$REGION" ]; then die "$v is set to a different region; unset it (this runbook is pinned to $REGION)"; fi
  done
}

# Account guard. EXPECTED_ACCOUNT_ID comes from the owner's shell; the account actually reached is compared before any write.
check_account() {
  : "${EXPECTED_ACCOUNT_ID:?export EXPECTED_ACCOUNT_ID=<the 12-digit account id> first}"
  [[ "$EXPECTED_ACCOUNT_ID" =~ ^[0-9]{12}$ ]] || die "EXPECTED_ACCOUNT_ID must be 12 digits"
  ACCOUNT_ID="$(awsr sts get-caller-identity --query Account --output text | tr -d '\r')"   # a native Windows CLI may end lines with CR
  [ "$ACCOUNT_ID" = "$EXPECTED_ACCOUNT_ID" ] || die "the credentials reach a different account than EXPECTED_ACCOUNT_ID (ending ...${ACCOUNT_ID: -4}); nothing was done"
  say "account ...${ACCOUNT_ID: -4} matches EXPECTED_ACCOUNT_ID; region $REGION"
}

# Derive every name from the run id: names are deterministic, so teardown can find resources even if an ID was never recorded.
use_run() {
  RUN_ID="$1"
  [[ "$RUN_ID" =~ ^r[0-9]{10}-[0-9a-f]{6}$ ]] || die "bad run id '$RUN_ID' (expected rYYMMDDHHMM-xxxxxx)"
  RUN_DIR="$RUNS_DIR/$RUN_ID"; STATE="$RUN_DIR/state.env"
  NAME="$PROJECT-$RUN_ID"
  DB_ID="$NAME"; BUCKET="$NAME"; PGROUP="$NAME-pg16"; DBSUBNETGRP="$NAME-subnets"; ROLE_NAME="$NAME-runner"; PROFILE_NAME="$NAME-runner"
  DB_ARN_EXPECTED="arn:aws:rds:$REGION:${ACCOUNT_ID:-ACCOUNT}:db:$DB_ID"
}

# Run id for scripts that continue a run: the argument, else the last run (printed, never silent).
pick_run() {
  local r="${1:-}"
  if [ -z "$r" ]; then [ -f "$RUNS_DIR/LAST_RUN" ] || die "no run id given and no LAST_RUN"; r="$(cat "$RUNS_DIR/LAST_RUN")"; fi
  use_run "$r"; say "run $RUN_ID"
}

# Record one resource ID the moment its create call succeeds. Keys and values are validated so the file can be sourced safely.
rec() {
  [[ "$1" =~ ^[A-Z0-9_]+$ ]] || die "bad state key"
  [[ "$2" =~ ^[A-Za-z0-9._:/@=-]+$ ]] || die "bad state value for $1"
  printf '%s=%s\n' "$1" "$2" >> "$STATE"
  printf -v "$1" '%s' "$2"
  echo "   recorded $1=$2"
}
load_state() { [ -f "$STATE" ] || die "no state file for $RUN_ID ($STATE)"; set +u; . "$STATE"; set -u; }

tag_spec() { printf 'ResourceType=%s,Tags=[{Key=Name,Value=%s},{Key=Project,Value=%s},{Key=RunId,Value=%s},{Key=ExpiresBy,Value=%s}]' "$1" "$2" "$PROJECT" "$RUN_ID" "$EXPIRES_BY"; }

# The absolute teardown deadline is recorded in state.env (DEADLINE_EPOCH / DEADLINE_UTC) before the first create call.
deadline_epoch() { echo "${DEADLINE_EPOCH:-$(( ${START_EPOCH:-0} + HARD_LIMIT_SECONDS ))}"; }
within_time_box() {
  local now d; now="$(date -u +%s)"; d="$(deadline_epoch)"
  [ "$now" -lt "$d" ] || die "past the teardown deadline ${DEADLINE_UTC:-(see state.env)}: run 90-teardown.sh $RUN_ID now"
  echo "   $(( (d - now) / 60 )) min until the teardown deadline ${DEADLINE_UTC:-}"
}

confirm() { # prompt
  [ "${ASSUME_YES:-}" = 1 ] && return 0
  local a; read -r -p "$1 Type YES to continue: " a; [ "$a" = YES ] || die "not confirmed; nothing was done"
}
