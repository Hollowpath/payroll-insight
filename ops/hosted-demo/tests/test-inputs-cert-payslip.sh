#!/usr/bin/env bash
# OFFLINE checks (no AWS, no network) of: the explicit inputs (hostname, allowed HTTPS CIDR, absolute deadline, certificate method, lifetime and cost ceiling),
# the certificate validation (hostname, key match, expiry before the deadline, self-signed), and the payslip file-versus-checksum comparison.
# Run from Git Bash:  bash ops/hosted-demo/tests/test-inputs-cert-payslip.sh
set -u
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'   # Git Bash must not rewrite -subj /CN=...
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"; OPS="$HERE/.."
FAILS=0; PASSES=0
ok()  { PASSES=$((PASSES+1)); echo "PASS $*"; }
bad() { FAILS=$((FAILS+1)); echo "FAIL $*"; }
yes_() { if eval "$2"; then ok "$1"; else bad "$1"; fi; }
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
L() { ( . "$OPS/lib.sh"; "$@" ); }   # run one lib function in a subshell

echo "=== A. hostname"
for h in hr-demo.example.org a.b.co demo1.example.com; do L valid_host "$h" && ok "accepted: $h" || bad "rejected a good name: $h"; done
for h in "" localhost Example.org 1.2.3.4 10.0.0.1 ec2-1-2-3-4.compute.amazonaws.com x.auth.ap-southeast-1.amazoncognito.com -bad.example.org "a b.example.org" "demo.example.org/path" "demo..example.org"; do
  L valid_host "$h" && bad "accepted a bad name: '$h'" || ok "refused: '$h'"; done
echo "=== B. allowed HTTPS CIDR"
for c in 203.0.113.0/24 198.51.100.7/32 10.0.0.0/8 0.0.0.0/0; do L valid_cidr "$c" && ok "accepted: $c" || bad "rejected a good CIDR: $c"; done
for c in "" 203.0.113.0 203.0.113.0/33 300.1.1.1/24 1.2.3/24 10.0.0.0/0 ::/0 "203.0.113.0/24,10.0.0.0/8" abc/24; do L valid_cidr "$c" && bad "accepted a bad CIDR: '$c'" || ok "refused: '$c'"; done

echo "=== C. check_inputs: deadline, lifetime, ceiling, certificate method, open ingress"
NOW=1798761600   # fixed clock for the tests (UTC)
iso() { date -u -d "@$1" +%Y-%m-%dT%H:%M:%SZ; }
base="DEMO_HOST=hr-demo.example.org ALLOWED_HTTPS_CIDR=203.0.113.0/24 CERT_METHOD=dns01-file CERT_DIR=/x COMPOSE_VERSION=v2.40.3 COMPOSE_SHA256=$(printf 'a%.0s' $(seq 1 64)) NOW_EPOCH=$NOW"
chk() { # label expect(0|1) extra-env... ; DEMO_DEADLINE_UTC given in the extras
  local label="$1" want="$2"; shift 2
  local out rc; out="$(env -i PATH="$PATH" HOME="$HOME" $base "$@" bash -c ". '$OPS/lib.sh'; check_inputs; echo \"lifetime=\$LIFETIME_HOURS est=\$EST_USD\"" 2>&1)"; rc=$?
  if [ "$want" = 0 ]; then [ $rc -eq 0 ] && ok "$label ($(echo "$out" | tail -1))" || bad "$label: $out"; else [ $rc -ne 0 ] && ok "$label: refused" || bad "$label: accepted"; fi
  LAST="$out"
}
chk "24 h from now is accepted" 0 "DEMO_DEADLINE_UTC=$(iso $((NOW+86400)))"
echo "$LAST" | grep -q 'lifetime=24 est=1.4[89]\|lifetime=24 est=1.50' && ok "the 24 h estimate is about USD 1.49 (plan: 1.49)" || bad "estimate for 24 h: $LAST"
chk "8 h from now is accepted" 0 "DEMO_DEADLINE_UTC=$(iso $((NOW+28800)))"
echo "$LAST" | grep -q 'est=0.50\|est=0.49' && ok "the 8 h estimate is about USD 0.50 (plan: 0.50)" || bad "estimate for 8 h: $LAST"
chk "a deadline in the past" 1 "DEMO_DEADLINE_UTC=$(iso $((NOW-60)))"
chk "a deadline 30 minutes away (less than one hour)" 1 "DEMO_DEADLINE_UTC=$(iso $((NOW+1800)))"
chk "a deadline 25 h away exceeds the proposed 24 h lifetime" 1 "DEMO_DEADLINE_UTC=$(iso $((NOW+90000)))"; echo "$LAST" | grep -q 'proposed lifetime is 24' && ok "...and says so" || bad "message: $LAST"
chk "a local-time deadline format is refused" 1 "DEMO_DEADLINE_UTC=2026-12-05T09:00:00+08:00"
chk "a missing deadline" 1
chk "48 h is allowed only when raised explicitly and under the USD 3 ceiling" 0 "DEMO_DEADLINE_UTC=$(iso $((NOW+172800)))" DEMO_MAX_LIFETIME_HOURS=48
chk "49 h would cost over USD 3 and is refused even when raised" 1 "DEMO_DEADLINE_UTC=$(iso $((NOW+49*3600)))" DEMO_MAX_LIFETIME_HOURS=100; echo "$LAST" | grep -q 'above the USD 3 ceiling' && ok "...and names the ceiling" || bad "message: $LAST"
chk "open HTTPS (0.0.0.0/0) without ALLOW_OPEN_HTTPS" 1 "DEMO_DEADLINE_UTC=$(iso $((NOW+86400)))" ALLOWED_HTTPS_CIDR=0.0.0.0/0
chk "open HTTPS with ALLOW_OPEN_HTTPS=yes" 0 "DEMO_DEADLINE_UTC=$(iso $((NOW+86400)))" ALLOWED_HTTPS_CIDR=0.0.0.0/0 ALLOW_OPEN_HTTPS=yes
chk "http01 without the port-80 acknowledgement" 1 "DEMO_DEADLINE_UTC=$(iso $((NOW+86400)))" CERT_METHOD=http01 ACME_EMAIL=owner@example.org CERTBOT_IMAGE=certbot/certbot:v9.9.9
chk "http01 with the acknowledgement" 0 "DEMO_DEADLINE_UTC=$(iso $((NOW+86400)))" CERT_METHOD=http01 ACME_EMAIL=owner@example.org CERTBOT_IMAGE=certbot/certbot:v9.9.9 ALLOW_PORT80_WINDOW=yes
chk "an unknown certificate method" 1 "DEMO_DEADLINE_UTC=$(iso $((NOW+86400)))" CERT_METHOD=acm
chk "a malformed Compose checksum" 1 "DEMO_DEADLINE_UTC=$(iso $((NOW+86400)))" COMPOSE_SHA256=abc
chk "a bad host name" 1 "DEMO_DEADLINE_UTC=$(iso $((NOW+86400)))" DEMO_HOST=1.2.3.4
chk "a bad CIDR" 1 "DEMO_DEADLINE_UTC=$(iso $((NOW+86400)))" ALLOWED_HTTPS_CIDR=203.0.113.0/40
yes_ "t3.micro is cheaper than t3.small (estimate follows HOST_TYPE)" '[ "$(HOST_TYPE=t3.micro L hourly_usd)" \< "$(L hourly_usd)" ]'
yes_ "the proposed settings are the 24 h lifetime and the USD 3 ceiling" 'L eval "[ \"\$PROPOSED_LIFETIME_HOURS\" = 24 ] && [ \"\$CEILING_USD\" = 3 ]"'

echo "=== D. certificate validation (real certificates made here with openssl; nothing leaves this machine)"
. "$OPS/cert-lib.sh"
D="$TMP/cert"; mkdir -p "$D"; cd "$D" || exit 2
HOSTN=hr-demo.example.org; FAR=$((NOW + 2*86400))
NOWR="$(date -u +%s)"; UNTIL=$((NOWR + 86400))    # the "deadline" the real clock sees
mkca() { openssl req -x509 -newkey rsa:2048 -nodes -keyout ca.key -out ca.pem -days 30 -subj "/CN=test-ca" >/dev/null 2>&1; }
mkleaf() { # name san days
  openssl req -newkey rsa:2048 -nodes -keyout "$1.key" -out "$1.csr" -subj "/CN=$2" >/dev/null 2>&1
  printf 'subjectAltName=DNS:%s\n' "$2" > "$1.ext"
  openssl x509 -req -in "$1.csr" -CA ca.pem -CAkey ca.key -CAcreateserial -out "$1.pem" -days "$3" -extfile "$1.ext" >/dev/null 2>&1
}
mkca; mkleaf good "$HOSTN" 10; mkleaf other other.example.org 10; mkleaf short "$HOSTN" 1
cert_check good.pem good.key "$HOSTN" "$UNTIL" >/dev/null 2>&1 && ok "a CA-issued certificate for the host that outlives the deadline passes" || bad "good certificate refused: $(cert_check good.pem good.key "$HOSTN" "$UNTIL" 2>&1)"
out="$(cert_check other.pem other.key "$HOSTN" "$UNTIL" 2>&1)"; echo "$out" | grep -q 'does not name' && ok "a certificate for another name is refused (hostname check)" || bad "wrong-name certificate: $out"
out="$(cert_check good.pem other.key "$HOSTN" "$UNTIL" 2>&1)"; echo "$out" | grep -q 'key does not match' && ok "a private key that does not match is refused" || bad "key mismatch: $out"
out="$(cert_check short.pem short.key "$HOSTN" $((NOWR + 5*86400)) 2>&1)"; echo "$out" | grep -q 'expires before the teardown deadline' && ok "a certificate that expires before the deadline is refused" || bad "expiry: $out"
openssl req -x509 -newkey rsa:2048 -nodes -keyout ss.key -out ss.pem -days 10 -subj "/CN=$HOSTN" -addext "subjectAltName=DNS:$HOSTN" >/dev/null 2>&1
out="$(cert_check ss.pem ss.key "$HOSTN" "$UNTIL" 2>&1)"; echo "$out" | grep -q 'self-signed' && ok "a self-signed certificate is refused" || bad "self-signed: $out"
CERT_ALLOW_SELF_SIGNED=yes cert_check ss.pem ss.key "$HOSTN" "$UNTIL" >/dev/null 2>&1 && ok "...unless the test-only override is set" || bad "override"
out="$(cert_check missing.pem missing.key "$HOSTN" "$UNTIL" 2>&1)"; echo "$out" | grep -q 'missing or empty' && ok "missing files are refused" || bad "missing: $out"
! cert_check good.pem good.key "$HOSTN" "$UNTIL" 2>&1 | grep -qi 'BEGIN\|PRIVATE' && ok "the check prints no key material" || bad "key material in output"

echo "=== E. payslip files versus database rows (the restore check)"
. "$OPS/payslip-lib.sh"
R="$TMP/docs"; mkdir -p "$R"
mk() { # n -> creates <uuid>/<uuid>.pdf and prints 'key sha size'
  local a b; a="$(printf '00000000-0000-4000-8000-%012d' "$1")"; b="$(printf '11111111-0000-4000-8000-%012d' "$1")"
  mkdir -p "$R/$a"; printf 'synthetic payslip %s %s' "$1" "$RANDOM" > "$R/$a/$b.pdf"
  echo "$a/$b.pdf $(sha256sum "$R/$a/$b.pdf" | cut -d' ' -f1) $(wc -c < "$R/$a/$b.pdf" | tr -d '[:space:]')"
}
mk 1 > "$TMP/rows-good"; mk 2 >> "$TMP/rows-good"; mk 3 >> "$TMP/rows-good"
out="$(verify_payslips "$TMP/rows-good" "$R")"; rc=$?
[ $rc -eq 0 ] && ok "3 files that match their rows pass" || bad "good set failed: $out"
echo "$out" | grep -q 'ready_rows=3 ok=3 missing=0 size_mismatch=0 checksum_mismatch=0 malformed_rows=0 orphan_files=0' && ok "the counts are exact" || bad "counts: $out"
! echo "$out" | grep -qE '[0-9a-f]{64}|[0-9a-f]{8}-0000|\.pdf' && ok "the output carries no key, checksum or file name" || bad "output leaks identifiers"
# a restore of the wrong generation: one file altered in place with the SAME size
k1="$(sed -n 1p "$TMP/rows-good" | cut -d' ' -f1)"; cp "$R/$k1" "$TMP/orig"; printf 'X' | dd of="$R/$k1" bs=1 count=1 conv=notrunc 2>/dev/null
out="$(verify_payslips "$TMP/rows-good" "$R")"; rc=$?; [ $rc -ne 0 ] && echo "$out" | grep -q 'checksum_mismatch=1' && ok "a same-size altered file is caught by the checksum" || bad "same-size alteration: $out"
cp "$TMP/orig" "$R/$k1"
printf 'longer' >> "$R/$k1"; out="$(verify_payslips "$TMP/rows-good" "$R")"; rc=$?; [ $rc -ne 0 ] && echo "$out" | grep -q 'size_mismatch=1' && ok "a different-size file is caught by the size" || bad "size: $out"
cp "$TMP/orig" "$R/$k1"
k2="$(sed -n 2p "$TMP/rows-good" | cut -d' ' -f1)"; mv "$R/$k2" "$TMP/gone"; out="$(verify_payslips "$TMP/rows-good" "$R")"; rc=$?; [ $rc -ne 0 ] && echo "$out" | grep -q 'missing=1' && ok "a missing file (database newer than the volume) is caught" || bad "missing: $out"
mv "$TMP/gone" "$R/$k2"
mkdir -p "$R/99999999-0000-4000-8000-000000000009"; printf 'x' > "$R/99999999-0000-4000-8000-000000000009/99999999-0000-4000-8000-000000000008.pdf"
out="$(verify_payslips "$TMP/rows-good" "$R")"; rc=$?; [ $rc -eq 0 ] && echo "$out" | grep -q 'orphan_files=1' && ok "an extra file (volume newer than the database) is counted but is not a failure" || bad "orphan: $out"
printf '%s\n' "../../etc/passwd $(printf 'a%.0s' $(seq 1 64)) 5" > "$TMP/rows-bad"
out="$(verify_payslips "$TMP/rows-bad" "$R")"; rc=$?; [ $rc -ne 0 ] && echo "$out" | grep -q 'malformed_rows=1' && ok "a malformed row (path traversal) is reported and never used to build a path" || bad "malformed: $out"
: > "$TMP/rows-empty"; out="$(verify_payslips "$TMP/rows-empty" "$R")"; rc=$?; [ $rc -eq 0 ] && echo "$out" | grep -q 'ready_rows=0' && ok "no READY rows is a pass with zero rows (the report says so)" || bad "empty: $out"
yes_ "the query reads only READY rows, as the application does" 'echo "$ROWS_SQL" | grep -q "status = .READY."'

echo "=== D. the isolated synthetic rehearsal (REHEARSAL=yes) is allowed only for the domain-free restricted launch"
DL="DEMO_DEADLINE_UTC=$(iso $((NOW+43200)))"
LOCALCA="DEMO_HOST=hr-demo.test ALLOWED_HTTPS_CIDR=203.0.113.7/32 CERT_METHOD=local-ca CERT_DIR=/x LOCAL_CA_CERT=/y"
chk "REHEARSAL=yes on the local-ca launch (reserved name, /32) is accepted" 0 "$DL" $LOCALCA REHEARSAL=yes
chk "REHEARSAL=no or unset changes nothing" 0 "$DL" REHEARSAL=no
chk "REHEARSAL=yes with a public-certificate launch (dns01-file) is refused" 1 "$DL" REHEARSAL=yes; echo "$LAST" | grep -q "domain-free restricted launch" && ok "...and says why" || bad "message: $LAST"
chk "REHEARSAL=yes with http01 is refused" 1 "$DL" CERT_METHOD=http01 ACME_EMAIL=a@example.invalid CERTBOT_IMAGE=x ALLOW_PORT80_WINDOW=yes REHEARSAL=yes
chk "REHEARSAL=yes with a name that is not reserved is refused (local-ca itself refuses it)" 1 "$DL" DEMO_HOST=hr-demo.example.org ALLOWED_HTTPS_CIDR=203.0.113.7/32 CERT_METHOD=local-ca CERT_DIR=/x LOCAL_CA_CERT=/y REHEARSAL=yes
chk "REHEARSAL=yes with a /24 instead of one viewer's /32 is refused" 1 "$DL" DEMO_HOST=hr-demo.test ALLOWED_HTTPS_CIDR=203.0.113.0/24 CERT_METHOD=local-ca CERT_DIR=/x LOCAL_CA_CERT=/y REHEARSAL=yes
chk "any other REHEARSAL value is refused" 1 "$DL" $LOCALCA REHEARSAL=maybe
echo "--- the host's offset calculation (business = real + offset)"
eval "$(sed -n '/^rehearsal_offset()/,/^}/p' "$OPS/host-stages.sh")"
RN=1798761600; X="$(date -u -d 2026-01-30T11:00:00Z +%s)"
yes_ "a past target (the end of January, +08:00) gives a negative offset of exactly now minus target" '[ "$(rehearsal_offset 2026-01-30T19:00:00+08:00 $RN)" = "-PT$((RN - X))S" ]'
yes_ "the same instant written in Z gives the same offset" '[ "$(rehearsal_offset 2026-01-30T11:00:00Z $RN)" = "-PT$((RN - X))S" ]'
yes_ "a future target gives a positive PT offset" '[ "$(rehearsal_offset 2027-02-01T00:00:00Z $RN)" = "PT$(( $(date -u -d 2027-02-01T00:00:00Z +%s) - RN ))S" ]'
yes_ "the result is a well-formed ISO-8601 duration the application accepts" '[[ "$(rehearsal_offset 2026-02-27T19:00:00+08:00 $RN)" =~ ^-?PT[0-9]+S$ ]]'
for bad_t in "" "2026-01-30" "2026-01-30 19:00:00" "tomorrow" "2026-13-45T19:00:00Z" "2026-01-30T19:00:00+0800" "2026-01-30T19:00:00;rm"; do
  yes_ "a malformed target is refused: '$bad_t'" '! rehearsal_offset "$bad_t" $RN >/dev/null 2>&1'
done
yes_ "a target more than 400 days away is refused (code 2)" 'rehearsal_offset 2024-01-01T00:00:00Z $RN >/dev/null 2>&1; [ $? -eq 2 ]'

echo "=== E. optional features are off by default and validated: DOCUMENTS_WORKER and EXPLANATIONS=bedrock-mantle"
DL="DEMO_DEADLINE_UTC=$(iso $((NOW+43200)))"
chk "neither is set: accepted (both features stay off)" 0 "$DL"
chk "DOCUMENTS_WORKER=yes is accepted" 0 "$DL" DOCUMENTS_WORKER=yes
chk "DOCUMENTS_WORKER=maybe is refused" 1 "$DL" DOCUMENTS_WORKER=maybe
chk "EXPLANATIONS=bedrock-mantle with the defaults (eu-west-2, openai.gpt-oss-20b) is accepted" 0 "$DL" EXPLANATIONS=bedrock-mantle
chk "EXPLANATIONS=bedrock-mantle with an explicit region and model is accepted" 0 "$DL" EXPLANATIONS=bedrock-mantle BEDROCK_REGION=eu-west-1 BEDROCK_MODEL_ID=openai.gpt-oss-120b
chk "EXPLANATIONS=sqs is refused (SQS is a separate verification item, not wired into the launch)" 1 "$DL" EXPLANATIONS=sqs; echo "$LAST" | grep -q "separate verification item" && ok "...and says why" || bad "message: $LAST"
chk "EXPLANATIONS=yes is refused" 1 "$DL" EXPLANATIONS=yes
chk "a malformed region is refused" 1 "$DL" EXPLANATIONS=bedrock-mantle "BEDROCK_REGION=eu west 2"
chk "a malformed model id is refused" 1 "$DL" EXPLANATIONS=bedrock-mantle 'BEDROCK_MODEL_ID=bad;id'
chk "HRPAYROLL_REVIEW_PLANNER_ENABLED=true with EXPLANATIONS=bedrock-mantle is accepted" 0 "$DL" EXPLANATIONS=bedrock-mantle HRPAYROLL_REVIEW_PLANNER_ENABLED=true
chk "HRPAYROLL_REVIEW_PLANNER_ENABLED=false alone is accepted (the feature stays off)" 0 "$DL" HRPAYROLL_REVIEW_PLANNER_ENABLED=false
chk "HRPAYROLL_REVIEW_PLANNER_ENABLED=true alone is refused" 1 "$DL" HRPAYROLL_REVIEW_PLANNER_ENABLED=true; echo "$LAST" | grep -q "needs EXPLANATIONS=bedrock-mantle" && ok "...and says what it needs" || bad "message: $LAST"
chk "HRPAYROLL_REVIEW_PLANNER_ENABLED=true with EXPLANATIONS=no is refused" 1 "$DL" EXPLANATIONS=no HRPAYROLL_REVIEW_PLANNER_ENABLED=true
chk "HRPAYROLL_REVIEW_PLANNER_ENABLED=yes is refused" 1 "$DL" EXPLANATIONS=bedrock-mantle HRPAYROLL_REVIEW_PLANNER_ENABLED=yes

echo; echo "inputs/cert/payslip tests: $PASSES passed, $FAILS failed"
[ "$FAILS" -eq 0 ]
