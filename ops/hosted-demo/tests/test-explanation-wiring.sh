#!/usr/bin/env bash
# OFFLINE check (no AWS, no network, nothing started) of how the optional Bedrock Mantle explanation settings reach the hosted backend: the SHIPPED Compose files
# (docker-compose.hosted.yml + docker-compose.hosted-demo.yml) are resolved with `docker compose config`, first with an ordinary environment (feature OFF by default) and
# then with the lines the REAL explanation_kv / documents_worker_kv functions of host-stages.sh write for EXPLANATIONS=bedrock-mantle. Skips when Docker Compose or Python is missing.
# Run from Git Bash:  bash ops/hosted-demo/tests/test-explanation-wiring.sh
set -u
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"; OPS="$HERE/.."; ROOT="$OPS/../.."
FAILS=0; PASSES=0
ok()  { PASSES=$((PASSES+1)); echo "PASS $*"; }
bad() { FAILS=$((FAILS+1)); echo "FAIL $*"; }
yes_() { if ( eval "$2" ); then ok "$1"; else bad "$1"; fi; }
{ command -v docker >/dev/null 2>&1 && docker compose version >/dev/null 2>&1 && command -v python >/dev/null 2>&1; } || { echo "SKIP: docker compose or python is not available"; exit 0; }
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
base=$'HOSTED_DB_HOST=db.example.test\nHOSTED_DB_NAME=hrpayroll\nHOSTED_DB_CA_DIR=/tmp\nHOSTED_TLS_DIR=/tmp\n'
resolve() { # env-file -> JSON of the resolved model on stdout (docker.exe needs a native path for the env file)
  local f; f="$(cygpath -m "$1" 2>/dev/null || printf '%s' "$1")"
  ( cd "$ROOT" && docker compose -f docker-compose.hosted.yml -f docker-compose.hosted-demo.yml --env-file "$f" --profile setup --profile ops config --format json ); }
envof() { python -c "
import json,sys
m=json.load(sys.stdin); svc=sys.argv[1]
for k,v in sorted(m['services'][svc].get('environment',{}).items()): print(k+'='+str(v))" "$1"; }

printf '%s' "$base" > "$TMP/off.env"
resolve "$TMP/off.env" > "$TMP/off.json" 2>"$TMP/off.err" || { echo "compose config failed: $(head -c 300 "$TMP/off.err")"; exit 1; }
BO="$(envof backend < "$TMP/off.json")"
echo "=== default: the optional features are OFF"
yes_ "the explanation worker and Bedrock are explicitly false, the transport is the default (converse) and delivery is postgres" 'printf "%s\n" "$BO" | grep -qx "HRPAYROLL_EXPLANATION_WORKER_ENABLED=false" && printf "%s\n" "$BO" | grep -qx "HRPAYROLL_EXPLANATION_BEDROCK_ENABLED=false" && printf "%s\n" "$BO" | grep -qx "HRPAYROLL_EXPLANATION_BEDROCK_API=converse" && printf "%s\n" "$BO" | grep -qx "HRPAYROLL_EXPLANATION_DELIVERY_MODE=postgres"'
yes_ "the delivery mode and the flags are never an empty string (an empty value would not mean the default to the application)" '! printf "%s\n" "$BO" | grep -E "^HRPAYROLL_EXPLANATION_(DELIVERY_MODE|WORKER_ENABLED|BEDROCK_ENABLED|BEDROCK_API)=$"'
yes_ "the PDF worker is off by default" 'printf "%s\n" "$BO" | grep -qx "HRPAYROLL_DOCUMENTS_WORKER_ENABLED=false"'

echo "=== requested: the lines the real host-stage functions write reach the backend, and only the backend"
fns="$TMP/fns.sh"; { sed -n '/^documents_worker_kv()/p' "$OPS/host-stages.sh"; awk '/^explanation_kv\(\) \{/{f=1} f{print} f&&/^}/{exit}' "$OPS/host-stages.sh"; awk '/^review_kv\(\) \{/{f=1} f{print} f&&/^}/{exit}' "$OPS/host-stages.sh"; } > "$fns"
{ printf '%s' "$base"; ( . "$fns"; DOCUMENTS_WORKER=yes EXPLANATIONS=bedrock-mantle BEDROCK_REGION=eu-west-2 BEDROCK_MODEL_ID=openai.gpt-oss-20b; documents_worker_kv; explanation_kv ); } > "$TMP/on.env"
resolve "$TMP/on.env" > "$TMP/on.json" 2>"$TMP/on.err" || { echo "compose config (on) failed: $(head -c 300 "$TMP/on.err")"; exit 1; }
BN="$(envof backend < "$TMP/on.json")"
yes_ "the backend receives worker=true, bedrock=true, region, model, api=mantle and delivery=postgres" 'for kv in HRPAYROLL_EXPLANATION_WORKER_ENABLED=true HRPAYROLL_EXPLANATION_BEDROCK_ENABLED=true HRPAYROLL_EXPLANATION_BEDROCK_REGION=eu-west-2 HRPAYROLL_EXPLANATION_BEDROCK_MODEL_ID=openai.gpt-oss-20b HRPAYROLL_EXPLANATION_BEDROCK_API=mantle HRPAYROLL_EXPLANATION_DELIVERY_MODE=postgres HRPAYROLL_DOCUMENTS_WORKER_ENABLED=true; do printf "%s\n" "$BN" | grep -qx "$kv" || exit 1; done'
yes_ "no SQS setting, no queue URL, no AWS credential or API key variable reaches the backend" '! printf "%s\n" "$BN" | grep -qiE "SQS|QUEUE|AWS_|API_KEY|BEARER"'
yes_ "no other service (operator, cleanup, migrate, frontend, proxy) receives an explanation or document-worker setting" 'for s in operator cleanup migrate provision-maintenance frontend proxy; do envof "$s" < "$TMP/on.json" | grep -q "EXPLANATION\|DOCUMENTS_WORKER" && exit 1; done; exit 0'
yes_ "the values are identical whether the feature is on or off for every other backend setting (only the explanation and worker keys differ)" 'diff <(printf "%s\n" "$BO" | grep -v "^HRPAYROLL_EXPLANATION\|^HRPAYROLL_DOCUMENTS_WORKER") <(printf "%s\n" "$BN" | grep -v "^HRPAYROLL_EXPLANATION\|^HRPAYROLL_DOCUMENTS_WORKER") >/dev/null'
echo "=== AI Payroll Review: off by default and with explanations only; on only when both are requested"
yes_ "the planner is explicitly false by default and with explanations only" 'printf "%s\n" "$BO" | grep -qx "HRPAYROLL_REVIEW_PLANNER_ENABLED=false" && printf "%s\n" "$BN" | grep -qx "HRPAYROLL_REVIEW_PLANNER_ENABLED=false"'
{ printf '%s' "$base"; ( . "$fns"; EXPLANATIONS=bedrock-mantle BEDROCK_REGION=eu-west-2 BEDROCK_MODEL_ID=openai.gpt-oss-20b HRPAYROLL_REVIEW_PLANNER_ENABLED=true; explanation_kv; review_kv ); } > "$TMP/both.env"
resolve "$TMP/both.env" > "$TMP/both.json" 2>"$TMP/both.err" || { echo "compose config (both) failed: $(head -c 300 "$TMP/both.err")"; exit 1; }
BB="$(envof backend < "$TMP/both.json")"
yes_ "both requested: the backend receives planner=true with the Mantle settings" 'for kv in HRPAYROLL_REVIEW_PLANNER_ENABLED=true HRPAYROLL_EXPLANATION_BEDROCK_ENABLED=true HRPAYROLL_EXPLANATION_BEDROCK_API=mantle HRPAYROLL_EXPLANATION_BEDROCK_REGION=eu-west-2; do printf "%s\n" "$BB" | grep -qx "$kv" || exit 1; done'
yes_ "both requested: only the backend receives the planner setting" 'for s in operator cleanup migrate provision-maintenance frontend proxy; do envof "$s" < "$TMP/both.json" | grep -q "REVIEW" && exit 1; done; exit 0'
yes_ "no call-limit or timeout override is set, so the shipped limits apply" '! printf "%s\n" "$BB" | grep -qE "DAILY|TIMEOUT"'
yes_ "review_kv prints nothing when off, and refuses (printing nothing) when asked for without the Mantle explanations" '( . "$fns"; [ -z "$(review_kv)" ] && [ -z "$(HRPAYROLL_REVIEW_PLANNER_ENABLED=false review_kv)" ] && { out="$(EXPLANATIONS=no HRPAYROLL_REVIEW_PLANNER_ENABLED=true review_kv)"; [ $? -ne 0 ] && [ -z "$out" ]; } )'

echo "=== invalid input never reaches Compose"
yes_ "explanation_kv refuses a bad region or model id and prints nothing" '( . "$fns"; EXPLANATIONS=bedrock-mantle BEDROCK_REGION="eu west" BEDROCK_MODEL_ID=x; out="$(explanation_kv)"; rc=$?; [ $rc -ne 0 ] && [ -z "$out" ] )'
yes_ "explanation_kv prints nothing at all when the feature is off or unset" '( . "$fns"; [ -z "$(EXPLANATIONS=no explanation_kv)" ] && [ -z "$(unset EXPLANATIONS; explanation_kv)" ] )'

echo; echo "explanation wiring tests: $PASSES passed, $FAILS failed"
[ "$FAILS" -eq 0 ]
