#!/usr/bin/env bash
# Shared helpers for the owner-run hosted demo scripts (docs/hosted-demo-launch-plan.md, docs/hosted-demo-runbook.md). SOURCE this file; it makes no
# AWS call by itself. Nothing here prints a credential. The generic helpers mirror ops/rds-rehearsal/lib.sh (copied, not sourced, because that file
# pins rehearsal names); the readiness gate, the probe library and the teardown pattern are the rehearsal's proven ones.
set -euo pipefail
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'    # Git Bash must not rewrite "/aws/..." or "file://..."

readonly REGION=ap-southeast-1
readonly ENGINE_VERSION=16.16 DB_CLASS=db.t4g.micro DB_STORAGE_GIB=20
readonly PROJECT=hrp-demo
# PROPOSED SETTINGS (owner may change them, section 9 of the plan): 24-hour lifetime, USD 3 ceiling before credits.
readonly PROPOSED_LIFETIME_HOURS=24
readonly CEILING_USD=3
HOST_TYPE="${HOST_TYPE:-t3.small}"
case "$HOST_TYPE" in t3.micro|t3.small) ;; *) echo "HOST_TYPE must be t3.micro or t3.small (the two priced in the plan)" >&2; exit 1;; esac

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$HERE/../.." && pwd)"
REH="$ROOT_DIR/ops/rds-rehearsal"                      # the proven scripts this directory reuses
RUNS_DIR="${HOSTED_DEMO_RUNS_DIR:-$ROOT_DIR/.local/hosted-demo}"   # override only for the offline tests
IMG_DIR="$RUNS_DIR/images"
IMAGES=(migrate backend frontend)

awsr() { command aws --region "$REGION" --no-cli-pager "$@"; }
die()  { echo "ERROR: $*" >&2; exit 1; }
say()  { echo "== $*"; }
need() { command -v "$1" >/dev/null 2>&1 || die "missing tool: $1"; }
fileurl() { if command -v cygpath >/dev/null 2>&1; then printf 'file://%s' "$(cygpath -m "$1")"; else printf 'file://%s' "$1"; fi; }
lp() { if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s' "$1"; fi; }

check_region_env() {
  for v in AWS_REGION AWS_DEFAULT_REGION; do
    if [ -n "${!v:-}" ] && [ "${!v}" != "$REGION" ]; then die "$v is set to a different region; unset it (these scripts are pinned to $REGION)"; fi
  done
}
check_account() {
  : "${EXPECTED_ACCOUNT_ID:?export EXPECTED_ACCOUNT_ID=<the 12-digit account id> first}"
  [[ "$EXPECTED_ACCOUNT_ID" =~ ^[0-9]{12}$ ]] || die "EXPECTED_ACCOUNT_ID must be 12 digits"
  ACCOUNT_ID="$(awsr sts get-caller-identity --query Account --output text | tr -d '\r')"
  [ "$ACCOUNT_ID" = "$EXPECTED_ACCOUNT_ID" ] || die "the credentials reach a different account than EXPECTED_ACCOUNT_ID (ending ...${ACCOUNT_ID: -4}); nothing was done"
  say "account ...${ACCOUNT_ID: -4} matches EXPECTED_ACCOUNT_ID; region $REGION"
}

# ---- explicit inputs: hostname, allowed HTTPS CIDR, deadline, certificate method ------------------------------------------------------------
valid_host() { # a lowercase DNS name with at least two labels; not an address, not an AWS-owned name
  local h="${1:-}"
  [[ "$h" =~ ^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]([a-z0-9-]{0,61}[a-z0-9])?$ ]] || return 1
  [[ "$h" =~ ^[0-9.]+$ ]] && return 1
  [[ "$h" =~ \.(amazonaws\.com|amazoncognito\.com|compute\.internal)$ ]] && return 1
  [ "${#h}" -le 253 ]
}
valid_cidr() { # a.b.c.d/n with octets 0-255 and n 0-32; n=0 only as exactly 0.0.0.0/0
  local c="${1:-}" ip n o
  [[ "$c" =~ ^[0-9]{1,3}(\.[0-9]{1,3}){3}/[0-9]{1,2}$ ]] || return 1
  ip="${c%/*}"; n="${c#*/}"
  for o in ${ip//./ }; do [ "$((10#$o))" -le 255 ] || return 1; done
  [ "$((10#$n))" -le 32 ] || return 1
  [ "$((10#$n))" -eq 0 ] && [ "$ip" != 0.0.0.0 ] && return 1
  return 0
}
iso_to_epoch() { # YYYY-MM-DDTHH:MM:SSZ -> epoch seconds (UTC), or fail
  [[ "${1:-}" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$ ]] || return 1
  date -u -d "$1" +%s 2>/dev/null
}
# Hourly cost of everything that bills while the demo exists, USD, from the plan's section 7 (official price files read 2026-12-04).
hourly_usd() { # prints USD per hour for HOST_TYPE
  local ec2=0.0264; [ "$HOST_TYPE" = t3.micro ] && ec2=0.0132
  awk -v ec2="$ec2" -v rds_gib="$DB_STORAGE_GIB" 'BEGIN{printf "%.6f", 0.025 + rds_gib*0.138/730 + ec2 + 0.005 + 15*0.096/730}'
}
estimate_usd() { awk -v h="$(hourly_usd)" -v n="$1" 'BEGIN{printf "%.2f", h*n}'; }

# Validates the four explicit inputs. NOW_EPOCH may be set by the offline tests. Sets DEMO_DEADLINE_EPOCH and LIFETIME_HOURS (rounded up).
check_inputs() {
  : "${DEMO_HOST:?export DEMO_HOST=<the public name of the demo, e.g. hr-demo.example.org>}"
  : "${ALLOWED_HTTPS_CIDR:?export ALLOWED_HTTPS_CIDR=<the viewers CIDR, e.g. 203.0.113.0/24; 0.0.0.0/0 only with ALLOW_OPEN_HTTPS=yes>}"
  : "${DEMO_DEADLINE_UTC:?export DEMO_DEADLINE_UTC=<absolute teardown deadline, e.g. 2026-12-05T09:00:00Z>}"
  : "${CERT_METHOD:?export CERT_METHOD=dns01-file or http01 (see docs/hosted-demo-runbook.md, section 3)}"
  valid_host "$DEMO_HOST" || die "DEMO_HOST is not an acceptable public DNS name (lowercase, two or more labels, not an address, not an amazonaws.com or amazoncognito.com name)"
  valid_cidr "$ALLOWED_HTTPS_CIDR" || die "ALLOWED_HTTPS_CIDR is not a valid IPv4 CIDR"
  if [ "$ALLOWED_HTTPS_CIDR" = 0.0.0.0/0 ] && [ "${ALLOW_OPEN_HTTPS:-}" != yes ]; then die "ALLOWED_HTTPS_CIDR=0.0.0.0/0 opens HTTPS to the whole internet; say so with ALLOW_OPEN_HTTPS=yes or give the viewers' CIDR"; fi
  case "$CERT_METHOD" in dns01-file) : "${CERT_DIR:?CERT_METHOD=dns01-file needs CERT_DIR=<directory holding fullchain.pem and privkey.pem>}";;
                         http01)     : "${ACME_EMAIL:?CERT_METHOD=http01 needs ACME_EMAIL}"; : "${CERTBOT_IMAGE:?CERT_METHOD=http01 needs CERTBOT_IMAGE=<reviewed, pinned certbot image reference>}"
                                     [ "${ALLOW_PORT80_WINDOW:-}" = yes ] || die "CERT_METHOD=http01 opens TCP 80 to 0.0.0.0/0 for the issuance window only; acknowledge with ALLOW_PORT80_WINDOW=yes (or use dns01-file, which never opens port 80)";;
                         *) die "CERT_METHOD must be dns01-file or http01";;
  esac
  : "${COMPOSE_VERSION:?export COMPOSE_VERSION=<reviewed Docker Compose release, e.g. v2.x.y>}"
  [[ "${COMPOSE_SHA256:-}" =~ ^[0-9a-f]{64}$ ]] || die "COMPOSE_SHA256 must be the 64-hex SHA-256 of that release's linux-x86_64 binary (from the release's checksums file; the host refuses to install anything else)"
  local now d; now="${NOW_EPOCH:-$(date -u +%s)}"
  DEMO_DEADLINE_EPOCH="$(iso_to_epoch "$DEMO_DEADLINE_UTC")" || die "DEMO_DEADLINE_UTC must look like 2026-12-05T09:00:00Z (UTC, with the Z)"
  d=$((DEMO_DEADLINE_EPOCH - now))
  [ "$d" -ge 3600 ] || die "the deadline is less than one hour away (or past); the stages need more than that"
  LIFETIME_HOURS=$(( (d + 3599) / 3600 ))
  local max="${DEMO_MAX_LIFETIME_HOURS:-$PROPOSED_LIFETIME_HOURS}"
  [ "$LIFETIME_HOURS" -le "$max" ] || die "the deadline is $LIFETIME_HOURS h away; the proposed lifetime is $PROPOSED_LIFETIME_HOURS h (set DEMO_MAX_LIFETIME_HOURS to change it, within the USD $CEILING_USD ceiling)"
  EST_USD="$(estimate_usd "$LIFETIME_HOURS")"
  awk -v e="$EST_USD" -v c="$CEILING_USD" 'BEGIN{exit !(e+0 <= c+0)}' || die "the estimate for $LIFETIME_HOURS h is USD $EST_USD, above the USD $CEILING_USD ceiling; choose an earlier deadline"
}

# ---- run bookkeeping (names derive from the run id, so teardown can find resources whose id was never recorded) ----------------------------
use_run() {
  RUN_ID="$1"
  [[ "$RUN_ID" =~ ^d[0-9]{10}-[0-9a-f]{6}$ ]] || die "bad run id '$RUN_ID' (expected dYYMMDDHHMM-xxxxxx)"
  RUN_DIR="$RUNS_DIR/$RUN_ID"; STATE="$RUN_DIR/state.env"
  NAME="$PROJECT-$RUN_ID"
  DB_ID="$NAME"; BUCKET="$NAME"; PGROUP="$NAME-pg16"; DBSUBNETGRP="$NAME-subnets"; ROLE_NAME="$NAME-host"; PROFILE_NAME="$NAME-host"
}
pick_run() {
  local r="${1:-}"
  if [ -z "$r" ]; then [ -f "$RUNS_DIR/LAST_RUN" ] || die "no run id given and no LAST_RUN"; r="$(cat "$RUNS_DIR/LAST_RUN")"; fi
  use_run "$r"; say "run $RUN_ID"
}
rec() {
  [[ "$1" =~ ^[A-Z0-9_]+$ ]] || die "bad state key"
  [[ "$2" =~ ^[A-Za-z0-9._:/@=-]+$ ]] || die "bad state value for $1"
  printf '%s=%s\n' "$1" "$2" >> "$STATE"; printf -v "$1" '%s' "$2"; echo "   recorded $1=$2"
}
load_state() { [ -f "$STATE" ] || die "no state file for $RUN_ID ($STATE)"; set +u; . "$STATE"; set -u; }
tag_spec() { printf 'ResourceType=%s,Tags=[{Key=Name,Value=%s},{Key=Project,Value=%s},{Key=RunId,Value=%s},{Key=ExpiresBy,Value=%s}]' "$1" "$2" "$PROJECT" "$RUN_ID" "$EXPIRES_BY"; }
deadline_epoch() { echo "${DEADLINE_EPOCH:?no deadline recorded}"; }
within_time_box() {
  local now d; now="$(date -u +%s)"; d="$(deadline_epoch)"
  [ "$now" -lt "$d" ] || die "past the teardown deadline ${DEADLINE_UTC:-(see state.env)}: run 90-teardown.sh $RUN_ID now"
  echo "   $(( (d - now) / 60 )) min until the teardown deadline ${DEADLINE_UTC:-}"
}
confirm() { [ "${ASSUME_YES:-}" = 1 ] && return 0; local a; read -r -p "$1 Type YES to continue: " a; [ "$a" = YES ] || die "not confirmed; nothing was done"; }

# Settings the shared readiness library (ops/rds-rehearsal/ready-lib.sh) reads. The host plays the rehearsal runner's part: SG_RUNNER names
# the host's security group so the sanitized diagnostics work unchanged.
READY_SCRIPT="$REH/runner-ready.sh"
READY_EXTRA_ARGS="need=compose"
set_ready_artifacts() {
  READY_ARTIFACTS=(); local i
  for i in "${IMAGES[@]}"; do READY_ARTIFACTS+=("images/$i.tar.gz=$IMG_DIR/$i.tar.gz"); done
  READY_ARTIFACTS+=("host/host-stages.sh=$HERE/host-stages.sh" "host/probe-lib.sh=$REH/probe-lib.sh" "host/cert-lib.sh=$HERE/cert-lib.sh" "host/payslip-lib.sh=$HERE/payslip-lib.sh")
}

# Resolve a name to its IPv4 address(es); DEMO_RESOLVE_CMD lets the offline tests substitute a stand-in.
resolve_host() {
  if [ -n "${DEMO_RESOLVE_CMD:-}" ]; then "$DEMO_RESOLVE_CMD" "$1"; return; fi
  if command -v getent >/dev/null 2>&1; then getent ahostsv4 "$1" | awk '{print $1}' | sort -u
  elif command -v nslookup >/dev/null 2>&1; then nslookup "$1" 2>/dev/null | awk '/^Address/ && !/#/ {print $2}' | tail -n +1 | sort -u
  else die "need getent or nslookup to check the DNS record"; fi
}
