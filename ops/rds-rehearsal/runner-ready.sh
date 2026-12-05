#!/bin/bash
# HARMLESS readiness check for the EC2 runner. 10-create.sh sends it over Session Manager BEFORE any database exists and before any
# database password is created or uploaded. It touches no database, reads no secret and prints only PASS / FAIL / INFO lines.
# Usage (on the runner): runner-ready.sh <bucket> <region> [key=expected-size-in-bytes ...]
BUCKET="${1:?bucket}"; REGION="${2:?region}"; shift 2
export AWS_DEFAULT_REGION="$REGION" PATH="$PATH:/usr/local/bin"
FAILS=0
pass() { echo "PASS $*"; }
fail() { echo "FAIL $*"; FAILS=$((FAILS+1)); }
info() { echo "INFO $*"; }

pass "session manager command ran (user $(id -un), $(uname -m))"
info "cloud-init: $(cloud-init status 2>/dev/null | head -1 | cut -c1-80)"

# Docker: user data installs it after boot, so allow up to 5 minutes.
n=0; until docker info >/dev/null 2>&1; do n=$((n+1)); [ "$n" -ge 30 ] && break; sleep "${READY_DOCKER_POLL:-10}"; done
if docker info >/dev/null 2>&1; then pass "docker daemon answers (server $(docker version --format '{{.Server.Version}}' 2>/dev/null | cut -c1-20))"
else fail "docker daemon does not answer after 5 minutes (systemd says: $(systemctl is-active docker 2>&1 | head -1 | cut -c1-20); user-data log lines: $(wc -l < /var/log/hrp-userdata.log 2>/dev/null || echo 0))"; fi

free_gib="$(df -BG --output=avail / 2>/dev/null | tail -1 | tr -dc 0-9)"
[ "${free_gib:-0}" -ge 3 ] && pass "free disk ${free_gib} GiB (need 3)" || fail "free disk ${free_gib:-unknown} GiB (need 3)"
info "memory available: $(awk '/MemAvailable/{printf "%d MiB", $2/1024}' /proc/meminfo 2>/dev/null)"

command -v aws >/dev/null 2>&1 && pass "aws cli present" || fail "aws cli missing"
if aws sts get-caller-identity --query Account --output text >/dev/null 2>&1; then pass "instance role credentials work"; else fail "instance role credentials do not work"; fi

# Access to the staged artifacts: size must match what was uploaded, and a ranged read must be allowed (s3:GetObject).
for kv in "$@"; do
  # Optional extra requirement (ops/hosted-demo): need=compose checks the Docker Compose plugin the hosted stack runs on.
  if [ "$kv" = need=compose ]; then docker compose version >/dev/null 2>&1 && pass "docker compose plugin present ($(docker compose version --short 2>/dev/null | cut -c1-20))" || fail "docker compose plugin missing"; continue; fi
  key="${kv%%=*}"; want="${kv##*=}"
  got="$(aws s3api head-object --bucket "$BUCKET" --key "$key" --query ContentLength --output text 2>/dev/null)"
  if [ "$got" = "$want" ]; then pass "staged $key: $got bytes (as uploaded)"; else fail "staged $key: size '${got:-unreadable}', uploaded $want"; continue; fi
  aws s3api get-object --bucket "$BUCKET" --key "$key" --range bytes=0-1023 /dev/null >/dev/null 2>&1 && pass "staged $key: readable" || fail "staged $key: ranged read refused"
done

# Outbound HTTPS to the RDS trust store host. A bounded retry for TRANSIENT failures only; the check stays fail-closed (every attempt failing is a FAIL, and the gate
# then stops before RDS exists). Each attempt prints ONE sanitized line: the curl exit code, a fixed category and the HTTP status. curl's own error text is never
# printed (it names the host and, behind a proxy, can contain addresses). The category is a fact about THIS attempt, not a proven cause.
TRUST_URL="https://truststore.pki.rds.amazonaws.com/global/global-bundle.pem"
https_category() { # CURL_EXIT -> ok | dns | timeout | connect | tls | http | reset | other
  case "$1" in
    0) echo ok;;
    5|6) echo dns;;                                  # could not resolve proxy / host
    28) echo timeout;;                               # operation or connection timed out
    7) echo connect;;                                # connection refused / unreachable
    35|51|53|54|58|59|60|64|66|77|80|82|83|90|91) echo tls;;   # handshake, certificate, trust-store, pinning
    52|55|56) echo reset;;                           # empty reply, send/receive failure, connection reset
    22) echo http;;                                  # server answered with an HTTP error status (-f)
    *) echo other;;
  esac
}
https_transient() { # CATEGORY HTTP_CODE -> 0 if another attempt is worthwhile
  case "$1" in
    dns|timeout|connect|reset|other) return 0;;
    http) case "$2" in 429|5[0-9][0-9]) return 0;; *) return 1;; esac;;   # a 4xx other than 429 will not change by waiting
    *) return 1;;                                                       # tls: a verification or handshake failure is not a transient network fault
  esac
}
trust_store_check() {
  local tries="${READY_HTTPS_TRIES:-3}" pause="${READY_HTTPS_PAUSE:-5}" n=0 rc=0 code cat_=""
  while [ "$n" -lt "$tries" ]; do
    n=$((n+1))
    code="$(curl -fsSI --max-time "${READY_HTTPS_MAX_TIME:-20}" -o /dev/null -w '%{http_code}' "$TRUST_URL" 2>/dev/null)"; rc=$?
    code="$(printf '%s' "$code" | tr -dc 0-9 | cut -c1-3)"; code="${code:-000}"
    cat_="$(https_category "$rc")"
    if [ "$rc" -eq 0 ]; then
      [ "$n" -gt 1 ] && info "trust store HTTPS: recovered on attempt $n of $tries"
      pass "outbound HTTPS reaches the RDS trust store host (attempt $n of $tries, HTTP $code)"; return 0
    fi
    info "trust store HTTPS attempt $n of $tries: curl exit $rc, category $cat_, HTTP $code"
    https_transient "$cat_" "$code" || break
    [ "$n" -lt "$tries" ] && sleep "$pause"
  done
  fail "outbound HTTPS to the RDS trust store host failed after $n attempt(s) (last: curl exit $rc, category $cat_, HTTP $code; a category is a fact about the attempt, not a proven cause)"
}
trust_store_check

[ "$FAILS" -eq 0 ]
