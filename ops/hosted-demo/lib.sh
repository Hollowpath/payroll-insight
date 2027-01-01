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
  : "${CERT_METHOD:?export CERT_METHOD=local-ca, dns01-file or http01 (see docs/hosted-demo-runbook.md, sections 3 and 12)}"
  if [ "$CERT_METHOD" = local-ca ]; then
    valid_local_host "$DEMO_HOST" || die "DEMO_HOST for local-ca must be a lowercase name under a reserved TLD (.test, .example or .internal; never .local or .localhost), e.g. hr-demo.test"
  else
    valid_host "$DEMO_HOST" || die "DEMO_HOST is not an acceptable public DNS name (lowercase, two or more labels, not an address, not an amazonaws.com or amazoncognito.com name)"
    ! is_local_tld "$DEMO_HOST" || die "DEMO_HOST ends in a reserved or local TLD that no public CA can certify; use CERT_METHOD=local-ca for it"
  fi
  local oc; oc="$(check_origin "$DEMO_HOST")" || die "DEMO_HOST does not meet the app's hosted-origin or Cognito URL rules: $oc"
  valid_cidr "$ALLOWED_HTTPS_CIDR" || die "ALLOWED_HTTPS_CIDR is not a valid IPv4 CIDR"
  case "${DOCUMENTS_WORKER:-}" in ""|no|yes) ;; *) die "DOCUMENTS_WORKER must be yes or unset (yes starts the payslip PDF worker; off by default)" ;; esac
  case "${EXPLANATIONS:-}" in
    ""|no) ;;
    bedrock-mantle)   # OPTIONAL, off by default: Bedrock Mantle explanations over PostgreSQL delivery (docs/hosted-demo-runbook.md, section 21)
      BEDROCK_REGION="${BEDROCK_REGION:-eu-west-2}"; BEDROCK_MODEL_ID="${BEDROCK_MODEL_ID:-openai.gpt-oss-20b}"
      [[ "$BEDROCK_REGION" =~ ^[a-z]{2}(-[a-z]+)+-[0-9]$ ]] || die "BEDROCK_REGION is not a region name (for example eu-west-2)"
      [[ "$BEDROCK_MODEL_ID" =~ ^[A-Za-z0-9._:-]{3,100}$ ]] || die "BEDROCK_MODEL_ID is not a plain model id (for example openai.gpt-oss-20b)" ;;
    *) die "EXPLANATIONS must be bedrock-mantle or unset (SQS delivery is a separate verification item, section 22, and is not wired into the launch)" ;;
  esac
  case "${HRPAYROLL_REVIEW_PLANNER_ENABLED:-}" in   # OPTIONAL, off by default: AI Payroll Review's planner (runbook section 21). It calls the model through the explanation client.
    ""|false) ;;
    true) [ "${EXPLANATIONS:-}" = bedrock-mantle ] || die "HRPAYROLL_REVIEW_PLANNER_ENABLED=true needs EXPLANATIONS=bedrock-mantle (the planner uses that model client, region, model and IAM statement, and it turns on Explain my pay's model too)" ;;
    *) die "HRPAYROLL_REVIEW_PLANNER_ENABLED must be true, false or unset" ;;
  esac
  case "${EMPLOYEE_INVITATIONS:-}" in   # OPT-IN, off by default: a disposable email-sign-in pool the app invites Employees into (docs/hosted-employee-invitations.md, runbook section 24)
    ""|no) [ -z "${INVITATION_VALIDITY_DAYS:-}" ] || die "INVITATION_VALIDITY_DAYS only applies with EMPLOYEE_INVITATIONS=yes" ;;
    yes) INVITATION_DAYS="${INVITATION_VALIDITY_DAYS:-1}"
         [[ "$INVITATION_DAYS" =~ ^[1-7]$ ]] || die "INVITATION_VALIDITY_DAYS must be a whole number of days from 1 to 7 (it is both the pool's temporary-password validity and the app's invitation expiry, P<days>D)" ;;
    *) die "EMPLOYEE_INVITATIONS must be yes or unset (yes creates the email-sign-in pool, grants the host role the account-lifecycle Cognito actions on that pool only and turns the app's invitation feature on)" ;;
  esac
  # Real-email Administrator bootstrap: REQUIRED whenever invitations are on (the email-sign-in pool has no usable synthetic address), refused otherwise (the legacy username pool cannot take one).
  # The Administrator is a real inbox, invited by Cognito itself, so no password is ever made or stored by the scripts. The address is NEVER recorded in state or run.env (they go to the bucket);
  # it is given again to 20-cognito.sh, and reaches the host only inside the private secrets/cognito.env.
  if [ "${EMPLOYEE_INVITATIONS:-}" = yes ]; then
    [ -n "${ADMIN_EMAIL:-}" ] || die "EMPLOYEE_INVITATIONS=yes needs ADMIN_EMAIL=<a real inbox you control>: Cognito emails the Administrator's temporary password there (the demo no longer makes a synthetic Administrator in this mode)"
    valid_real_email "$ADMIN_EMAIL" || die "ADMIN_EMAIL must be one real, deliverable address (name@domain.tld; no reserved or example domains, no spaces, quotes or separators)"
  elif [ -n "${ADMIN_EMAIL:-}" ]; then
    die "ADMIN_EMAIL only applies with EMPLOYEE_INVITATIONS=yes (the default pool signs in by username and cannot take an email address)"
  fi
  case "${REHEARSAL:-}" in
    ""|no) ;;
    yes) [ "$CERT_METHOD" = local-ca ] || die "REHEARSAL=yes (the synthetic rehearsal clock) needs the domain-free restricted launch: CERT_METHOD=local-ca, a reserved DEMO_HOST name and a /32 ALLOWED_HTTPS_CIDR" ;;
    *) die "REHEARSAL must be yes or unset" ;;
  esac
  if [ "$CERT_METHOD" = local-ca ]; then [[ "$ALLOWED_HTTPS_CIDR" == */32 ]] || die "CERT_METHOD=local-ca is for one viewer: ALLOWED_HTTPS_CIDR must be your own address as a /32 (e.g. 203.0.113.7/32)"; fi
  if [ "$ALLOWED_HTTPS_CIDR" = 0.0.0.0/0 ] && [ "${ALLOW_OPEN_HTTPS:-}" != yes ]; then die "ALLOWED_HTTPS_CIDR=0.0.0.0/0 opens HTTPS to the whole internet; say so with ALLOW_OPEN_HTTPS=yes or give the viewers' CIDR"; fi
  case "$CERT_METHOD" in
                         local-ca)   : "${CERT_DIR:?CERT_METHOD=local-ca needs CERT_DIR=<the leaf directory from local-ca.sh issue: fullchain.pem and privkey.pem only>}"
                                     : "${LOCAL_CA_CERT:?CERT_METHOD=local-ca needs LOCAL_CA_CERT=<path of the PUBLIC demo CA certificate, ca.pem; never the CA key>}";;
                         dns01-file) : "${CERT_DIR:?CERT_METHOD=dns01-file needs CERT_DIR=<directory holding fullchain.pem and privkey.pem>}";;
                         http01)     : "${ACME_EMAIL:?CERT_METHOD=http01 needs ACME_EMAIL}"; : "${CERTBOT_IMAGE:?CERT_METHOD=http01 needs CERTBOT_IMAGE=<reviewed, pinned certbot image reference>}"
                                     [ "${ALLOW_PORT80_WINDOW:-}" = yes ] || die "CERT_METHOD=http01 opens TCP 80 to 0.0.0.0/0 for the issuance window only; acknowledge with ALLOW_PORT80_WINDOW=yes (or use dns01-file, which never opens port 80)";;
                         *) die "CERT_METHOD must be local-ca, dns01-file or http01";;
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
  INVITE_POLICY_NAME="$NAME-invitations"      # the host role's SECOND inline policy: the eight account-lifecycle actions on the run's own pool (derived, so teardown finds it without state)
  DB_ID="$NAME"; BUCKET="$NAME"; PGROUP="$NAME-pg16"; DBSUBNETGRP="$NAME-subnets"; ROLE_NAME="$NAME-host"; PROFILE_NAME="$NAME-host"
}
# The account-lifecycle policy document: exactly the eight Cognito admin actions the application's account provider calls, on this run's own pool ARN. Nothing else, no wildcard resource, no other action.
#   invite / cancel / read: AdminCreateUser, AdminGetUser, AdminDeleteUser   suspend / reinstate: AdminDisableUser, AdminEnableUser   end tokens: AdminUserGlobalSignOut
#   reset password: AdminResetUserPassword   login-email change (held by the pool until the new address is verified): AdminUpdateUserAttributes
# VerifyUserAttribute is NOT here: the account holder calls it with their own access token, which needs no IAM permission. No AdminSetUserPassword, no AdminConfirmSignUp, no pool-level action.
LIFECYCLE_ACTIONS=(AdminCreateUser AdminGetUser AdminDeleteUser AdminDisableUser AdminEnableUser AdminResetUserPassword AdminUpdateUserAttributes AdminUserGlobalSignOut)
invitation_policy_json() { # <pool id> -> JSON on stdout
  [[ "${1:-}" =~ ^ap-southeast-1_[A-Za-z0-9]+$ ]] || die "not a pool id in $REGION: refusing to write an IAM policy"
  [[ "${ACCOUNT_ID:-}" =~ ^[0-9]{12}$ ]] || die "no account id: refusing to write an IAM policy"
  local a acts=""; for a in "${LIFECYCLE_ACTIONS[@]}"; do acts="$acts${acts:+,}\"cognito-idp:$a\""; done
  printf '{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":[%s],"Resource":"arn:aws:cognito-idp:%s:%s:userpool/%s"}]}\n' "$acts" "$REGION" "$ACCOUNT_ID" "$1"
}
# The address rules are the BACKEND's (HostedProvisioning and AccountEmailChangeService: the address is trimmed and lower-cased, at most 254 characters, and must match
# [a-z0-9._%+-]{1,64}@[a-z0-9.-]{1,185}), so an address the launch accepts is one the application accepts and stores unchanged. On top of that: a dotted domain ending in a 2 to 24 letter label,
# no empty, leading or trailing dot-or-hyphen label, and not a reserved or documentation domain (.invalid, .test, .example, .local, example.com/net/org, localhost).
norm_email() { printf '%s' "${1:-}" | tr 'A-Z' 'a-z'; }           # what the backend stores: lower case (the caller has already refused spaces and other bytes)
valid_real_email() {
  local e loc dom label
  e="$(norm_email "${1:-}")"
  [ "${#e}" -le 254 ] || return 1
  [[ "$e" =~ ^[a-z0-9._%+-]{1,64}@[a-z0-9.-]{1,185}$ ]] || return 1           # the backend's own pattern, exactly (64-character local part, 185-character domain)
  loc="${e%@*}"; dom="${e#*@}"
  [ "${#loc}" -le 64 ] && [ "${#dom}" -le 185 ] || return 1
  [[ "$dom" == *.* ]] || return 1
  [[ "${dom##*.}" =~ ^[a-z]{2,24}$ ]] || return 1
  local IFS=.; for label in $dom; do [[ "$label" =~ ^[a-z0-9]([a-z0-9-]*[a-z0-9])?$ ]] || return 1; done
  case "$dom" in localhost|*.localhost|*.invalid|*.test|*.example|*.local|example.com|example.net|example.org|*.example.com|*.example.net|*.example.org) return 1 ;; esac
  return 0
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
rec_quiet() { # like rec, but never prints the value: a provider subject (kept in state.env so teardown can address the user; not shown, not passed to any other script)
  [[ "$1" =~ ^[A-Z0-9_]+$ ]] || die "bad state key"
  [[ "$2" =~ ^[0-9a-f-]{36}$ ]] || die "bad subject value for $1"
  printf '%s=%s\n' "$1" "$2" >> "$STATE"; printf -v "$1" '%s' "$2"; echo "   recorded $1 (value not shown)"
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
READY_TEARDOWN_CMD="bash ops/hosted-demo/90-teardown.sh"   # what the readiness gate prints when it stops a hosted run
READY_EXTRA_ARGS="need=compose"
set_ready_artifacts() {
  READY_ARTIFACTS=(); local i
  for i in "${IMAGES[@]}"; do READY_ARTIFACTS+=("images/$i.tar.gz=$IMG_DIR/$i.tar.gz"); done
  READY_ARTIFACTS+=("host/host-stages.sh=$HERE/host-stages.sh" "host/probe-lib.sh=$REH/probe-lib.sh" "host/cert-lib.sh=$HERE/cert-lib.sh" "host/payslip-lib.sh=$HERE/payslip-lib.sh")
}

# Resolve a name to its IPv4 address(es); DEMO_RESOLVE_CMD lets the offline tests substitute a stand-in.
# ---- the one HTTPS origin: app origin, Cognito callback and sign-out URL are all built here, and checked against the rules of the app and of Cognito ----
# The app (HostedRuntimeSettings + HostedEndpointPolicy.STRICT) requires: https, a host, no credentials or fragment; redirect-uri EXACTLY origin + CALLBACK_PATH;
# signed-out-uri an address on origin. Cognito requires absolute https callback/logout URLs (http only for localhost), no fragment, no wildcard, at most 1024 characters.
CALLBACK_PATH=/api/auth/hosted/callback; SIGNED_OUT_PATH=/login
LOCAL_TLDS="test example internal"       # reserved or private-use: they never resolve publicly, so a public CA cannot issue for them
valid_local_host() { # the domain-free option: a lowercase name under a reserved TLD (RFC 2606 / 6761 / 9476), two or more labels. Never .local (mDNS) or .localhost (loopback)
  local h="${1:-}" t; valid_host "$h" || return 1
  t="${h##*.}"; for x in $LOCAL_TLDS; do [ "$t" = "$x" ] && return 0; done; return 1
}
is_local_tld() { local t="${1##*.}" x; for x in $LOCAL_TLDS local localhost; do [ "$t" = "$x" ] && return 0; done; return 1; }
origin_urls() { # <host> -> APP_ORIGIN CALLBACK_URL SIGNED_OUT_URL
  APP_ORIGIN="https://$1"; CALLBACK_URL="$APP_ORIGIN$CALLBACK_PATH"; SIGNED_OUT_URL="$APP_ORIGIN$SIGNED_OUT_PATH"
}
check_origin() { # <host>: prints one line per problem, returns non-zero if any. Offline; the live Cognito acceptance is a separate check (runbook section 12)
  local h="$1" rc=0 u; origin_urls "$h"
  case "$h" in localhost|*.localhost|127.*|0.0.0.0|::1|*:*|*@*|*/*|*#*|*\?*) echo "origin: host '$h' is a loopback, address, port, credential, path or fragment (the app refuses these)"; rc=1;; esac
  [ "${APP_ORIGIN%/}" = "$APP_ORIGIN" ] || { echo "origin: the origin has a trailing slash"; rc=1; }
  [ "$CALLBACK_URL" = "$APP_ORIGIN$CALLBACK_PATH" ] || { echo "origin: callback is not exactly origin + $CALLBACK_PATH"; rc=1; }
  case "$SIGNED_OUT_URL" in "$APP_ORIGIN/"*) : ;; *) echo "origin: the sign-out URL is not on the origin"; rc=1;; esac
  for u in "$APP_ORIGIN" "$CALLBACK_URL" "$SIGNED_OUT_URL"; do
    [[ "$u" == https://* ]] || { echo "origin: $u is not https"; rc=1; }
    [ "${#u}" -le 1024 ] || { echo "origin: a Cognito URL may not exceed 1024 characters"; rc=1; }
    case "$u" in *"*"*|*"#"*) echo "origin: Cognito callback and sign-out URLs may not contain a wildcard or fragment"; rc=1;; esac
  done
  return "$rc"
}
resolve_host() {
  if [ -n "${DEMO_RESOLVE_CMD:-}" ]; then "$DEMO_RESOLVE_CMD" "$1"; return; fi
  if command -v getent >/dev/null 2>&1; then getent ahostsv4 "$1" | awk '{print $1}' | sort -u
  elif command -v nslookup >/dev/null 2>&1; then nslookup "$1" 2>/dev/null | awk '/^Address/ && !/#/ {print $2}' | tail -n +1 | sort -u
  else die "need getent or nslookup to check the DNS record"; fi
}
