#!/usr/bin/env bash
# OFFLINE regression check (meant for Git Bash on Windows, runs anywhere bash does) for the carriage-return normalization of
# ops/rds-rehearsal/30-verify-network.sh. A native Windows AWS CLI can end text-output lines with CR LF; a verifier that compares
# "got" and "expected" strings must not fail on the CR, and must still fail on a real deviation.
# No AWS call is made: a fake `aws` on PATH answers every query for a healthy network, with LF or CRLF line endings, and can inject one
# deviation. Run: bash ops/rds-rehearsal/tests/test-network-verifier-crlf.sh
set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
VERIFIER="${VERIFIER:-$HERE/../30-verify-network.sh}"
FAILS=0; PASSES=0
ok()  { PASSES=$((PASSES+1)); echo "PASS $*"; }
bad() { FAILS=$((FAILS+1)); echo "FAIL $*"; }
CR=$'\r'

# ---- 1. the comparison helper itself (the real chk() extracted from the verifier) --------------------------------------------------
SRC="$(awk '/^chk\(\) \{/{f=1} f{print} f&&/^\}/{exit}' "$VERIFIER")"
[ -n "$SRC" ] && ok "extracted chk() from 30-verify-network.sh" || { bad "could not extract chk()"; echo "network verifier tests: $PASSES passed, $FAILS failed"; exit 1; }
eval "$SRC"   # chk() bumps a FAILS counter; it runs in a subshell below so the test counter is untouched
unit() { # description actual expected expected-outcome(PASS|FAIL)
  local out; out="$(chk "$1" "$2" "$3")"
  case "$out" in "PASS $1") [ "$4" = PASS ] && ok "unit: $1" || bad "unit: $1 passed but should have failed";;
                 "FAIL $1"*) [ "$4" = FAIL ] && ok "unit: $1" || bad "unit: $1 failed: $out";;
                 *) bad "unit: $1 unexpected output '$out'";; esac
}
unit "single value with a trailing CR"        "0${CR}"                              0                                  PASS
unit "multi-row text joined by tr (CR inside)" "tcp 443 443 1 None${CR};tcp 5432 5432 0 sg-1${CR};" "tcp 443 443 1 None;tcp 5432 5432 0 sg-1;" PASS
unit "space-joined list with a CR before the trailing space" "subnet-a subnet-b${CR} " "subnet-a subnet-b "              PASS
unit "LF-only input is unchanged"              "False True 16.16"                    "False True 16.16"                 PASS
unit "a real difference still fails (CR present)" "1${CR}"                          0                                  FAIL
unit "a real difference still fails (no CR)"  "1"                                    0                                  FAIL
unit "a CR does not make an empty value equal" "${CR}"                               "x"                                FAIL

# ---- 2. the whole verifier against a fake aws that answers with CRLF or LF -----------------------------------------------------------
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
BIN="$TMP/bin"; RUNS="$TMP/runs"; RUN=r2612041200-abcdef
mkdir -p "$BIN" "$RUNS/$RUN"
cat > "$RUNS/$RUN/state.env" <<EOF
ACCOUNT_ID=123456789012
START_EPOCH=1796365715
DEADLINE_EPOCH=1796387315
DEADLINE_UTC=2026-12-04T12:28:35Z
VPC_ID=vpc-0001
SUBNET_PRIV_A=subnet-pa
SUBNET_PRIV_B=subnet-pb
RT_PRIV=rtb-priv
SG_RUNNER=sg-run0001
SG_DB=sg-db0001
ENI_ID=eni-0001
DB_HOST=db.invalid
DB_CA_ID=rds-ca-rsa2048-g1
EOF
cat > "$BIN/aws" <<'EOF'
#!/usr/bin/env bash
# fake AWS CLI: no network. FAKE_EOL=crlf|lf, FAKE_BAD=<which check to break>
a="$*"; eol=$'\n'; [ "${FAKE_EOL:-lf}" = crlf ] && eol=$'\r\n'
row() { local IFS=$'\t'; printf '%s%s' "$*" "$eol"; }
bad() { [ "${FAKE_BAD:-}" = "$1" ]; }
case "$a" in
  *"sts get-caller-identity"*) row 123456789012 ;;
  *"length(SecurityGroups[0].IpPermissions)"*) if bad inbound; then row 1; else row 0; fi ;;
  *"IpPermissionsEgress"*) row tcp 443 443 1 None; bad egress || row tcp 5432 5432 0 sg-db0001 ;;
  *"SecurityGroups[0].IpPermissions[]"*) row tcp 5432 5432 0 0 sg-run0001 ;;
  *"Routes[].DestinationCidrBlock"*) row 10.77.0.0/16 ;;
  *"Associations[].SubnetId"*) row subnet-pa subnet-pb ;;
  *"describe-nat-gateways"*) row 0 ;;
  *"describe-vpc-endpoints"*) row 0 ;;
  *"describe-network-interfaces"*) row eni-0001 ;;
  *"PubliclyAccessible"*) if bad public; then row True True False 0 16.16 db.t4g.micro gp3 20 False vpc-0001; else row False True False 0 16.16 db.t4g.micro gp3 20 False vpc-0001; fi ;;
  *"DBSubnetGroup.Subnets"*) row subnet-pb subnet-pa ;;
  *"VpcSecurityGroups"*) row sg-db0001 ;;
  *"describe-db-parameters"*) row 1 ;;
  *) echo "fake aws: unhandled call: $a" >&2; exit 9 ;;
esac
EOF
chmod +x "$BIN/aws"

verify() { # eol bad -> sets OUT, RC
  OUT="$(RDS_REHEARSAL_RUNS_DIR="$RUNS" EXPECTED_ACCOUNT_ID=123456789012 FAKE_EOL="$1" FAKE_BAD="${2:-}" PATH="$BIN:$PATH" bash "$VERIFIER" "$RUN" 2>&1)"; RC=$?
}
count() { printf '%s\n' "$OUT" | grep -c "$1" | tr -d '[:space:]'; }

for eol in lf crlf; do
  verify "$eol"
  [ "$RC" -eq 0 ] && ok "$eol: healthy network -> exit 0" || { bad "$eol: healthy network -> exit $RC"; printf '%s\n' "$OUT" | grep -E '^(FAIL|ERROR)' | head -5; }
  [ "$(count '^FAIL')" = 0 ] && ok "$eol: no FAIL line" || bad "$eol: FAIL lines present"
  P="$(count '^PASS')"; [ "$P" -ge 13 ] && ok "$eol: $P PASS lines (all checks ran)" || bad "$eol: only $P PASS lines"
  printf '%s' "$OUT" | grep -q "$CR" && bad "$eol: output contains a CR" || ok "$eol: output is free of CR"
done

verify crlf inbound
{ [ "$RC" -ne 0 ] && printf '%s\n' "$OUT" | grep -q "^FAIL runner inbound rule count (got '1', expected '0')"; } \
  && ok "crlf: an inbound rule is still caught (exit $RC, 'got' shows the value without CR)" || { bad "crlf: inbound deviation not reported correctly"; printf '%s\n' "$OUT" | tail -4; }
verify crlf egress
{ [ "$RC" -ne 0 ] && printf '%s\n' "$OUT" | grep -q "^FAIL runner outbound rules"; } && ok "crlf: a missing outbound rule is still caught" || bad "crlf: egress deviation not reported"
verify crlf public
{ [ "$RC" -ne 0 ] && printf '%s\n' "$OUT" | grep -q "^FAIL database properties"; } && ok "crlf: a publicly accessible database is still caught" || bad "crlf: public database not reported"
verify lf inbound
{ [ "$RC" -ne 0 ] && printf '%s\n' "$OUT" | grep -q "^FAIL runner inbound rule count"; } && ok "lf: an inbound rule is caught" || bad "lf: inbound deviation not reported"

echo; echo "network verifier tests: $PASSES passed, $FAILS failed"
[ "$FAILS" -eq 0 ]
