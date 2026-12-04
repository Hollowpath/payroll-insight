#!/usr/bin/env bash
# READ-ONLY preflight. Makes only Describe/Get/List calls and writes nothing in AWS. Prints names, counts and yes/no, never credentials.
. "$(dirname "$0")/lib.sh"
FAILS=0
ok()   { echo "PASS $*"; }
bad()  { echo "FAIL $*"; FAILS=$((FAILS+1)); }

say "tools"
for t in aws docker openssl curl gzip date; do need "$t"; done
case "$(command aws --version 2>&1)" in aws-cli/2.*) ok "AWS CLI v2";; *) bad "AWS CLI v2 required (--no-cli-pager, file:// handling)";; esac
[ -n "${AWS_PROFILE:-}" ] || echo "NOTE AWS_PROFILE is not set; the CLI's default credential chain is used (keys are never printed or pasted here)"

say "account and region (before anything else)"
check_region_env
check_account

say "file:// path form works with this CLI (read-only call)"
mkdir -p "$RUNS_DIR"; chmod 700 "$RUNS_DIR"
printf '[{"Name":"tag:Project","Values":["%s"]}]' "$PROJECT" > "$RUNS_DIR/filters.json"
if awsr ec2 describe-vpcs --filters "$(fileurl "$RUNS_DIR/filters.json")" --query 'length(Vpcs)' --output text >/dev/null; then ok "file:// parameter"; else bad "file:// parameter not accepted: the create script would fail"; fi
rm -f "$RUNS_DIR/filters.json"

say "pinned database settings are orderable (read-only)"
OPT="$(awsr rds describe-orderable-db-instance-options --engine postgres --engine-version "$ENGINE_VERSION" --db-instance-class "$DB_CLASS" \
  --query "OrderableDBInstanceOptions[?StorageType=='gp3' && MinStorageSize<=\`$DB_STORAGE_GIB\` && MaxStorageSize>=\`$DB_STORAGE_GIB\`] | [0].[StorageType,MinStorageSize,MaxStorageSize]" --output text)"
{ [ -n "$OPT" ] && [ "$OPT" != None ]; } && ok "postgres $ENGINE_VERSION $DB_CLASS gp3 ${DB_STORAGE_GIB} GiB orderable ($OPT)" || bad "postgres $ENGINE_VERSION $DB_CLASS gp3 ${DB_STORAGE_GIB} GiB is not orderable here"
FAM="$(awsr rds describe-db-engine-versions --engine postgres --engine-version "$ENGINE_VERSION" --query 'DBEngineVersions[0].DBParameterGroupFamily' --output text)"
[ "$FAM" = postgres16 ] && ok "parameter group family $FAM" || bad "unexpected parameter group family '$FAM'"
echo "INFO default CA for new launches: $(awsr rds describe-certificates --query 'DefaultCertificateForNewLaunches' --output text)"

say "availability zones and runner type"
for az in a b; do
  s="$(awsr ec2 describe-availability-zones --zone-names "${REGION}${az}" --query 'AvailabilityZones[0].State' --output text 2>/dev/null || true)"
  [ "$s" = available ] && ok "${REGION}${az} available" || bad "${REGION}${az} not available to this account"
done
n="$(awsr ec2 describe-instance-type-offerings --location-type availability-zone --filters "Name=instance-type,Values=$RUNNER_TYPE" "Name=location,Values=${REGION}a" --query 'length(InstanceTypeOfferings)' --output text)"
[ "$n" = 1 ] && ok "$RUNNER_TYPE offered in ${REGION}a" || bad "$RUNNER_TYPE not offered in ${REGION}a"

say "quotas that would make creation fail half way (counts only)"
v="$(awsr ec2 describe-vpcs --query 'length(Vpcs)' --output text)"; g="$(awsr ec2 describe-internet-gateways --query 'length(InternetGateways)' --output text)"
echo "INFO VPCs in region: $v (default limit 5), internet gateways: $g (default limit 5)"
{ [ "$v" -lt 5 ] && [ "$g" -lt 5 ]; } && ok "room for one VPC and one internet gateway" || bad "VPC or internet gateway quota may be reached"

say "no leftovers from an earlier rehearsal (any run)"
L1="$(awsr ec2 describe-vpcs --filters "Name=tag:Project,Values=$PROJECT" --query 'Vpcs[].VpcId' --output text)"
L2="$(awsr rds describe-db-instances --query "DBInstances[?starts_with(DBInstanceIdentifier,'$PROJECT-')].DBInstanceIdentifier" --output text)"
L3="$(awsr iam list-roles --query "Roles[?starts_with(RoleName,'$PROJECT-')].RoleName" --output text)"
L4="$(awsr s3api list-buckets --query "Buckets[?starts_with(Name,'$PROJECT-')].Name" --output text)"
L5="$(awsr ec2 describe-instances --filters "Name=tag:Project,Values=$PROJECT" "Name=instance-state-name,Values=pending,running,stopping,stopped" --query 'Reservations[].Instances[].InstanceId' --output text)"
if [ -z "$L1$L2$L3$L4$L5" ]; then ok "nothing tagged or named $PROJECT exists"; else bad "leftovers exist (vpc: ${L1:-none}; rds: ${L2:-none}; roles: ${L3:-none}; buckets: ${L4:-none}; instances: ${L5:-none}): tear them down first"; fi

say "local inputs"
[ -s "$IMG_DIR/migrate.tar.gz" ] && [ -s "$IMG_DIR/backend.tar.gz" ] && ok "image archives present" || echo "NOTE image archives missing: run ops/rds-rehearsal/05-build-images.sh before 10-create.sh"
echo "INFO authorization: ceiling USD $CEILING_USD before credits, hard stop $((HARD_LIMIT_SECONDS/3600)) hours; estimate about USD 0.30 for six hours"

[ "$FAILS" -eq 0 ] && { say "preflight passed (read-only; nothing was created)"; exit 0; }
die "$FAILS preflight check(s) failed; nothing was created"
