#!/usr/bin/env bash
# TEARDOWN. Independent of the runner, the agent session and the other scripts: it needs only the AWS CLI, the owner's credentials,
# EXPECTED_ACCOUNT_ID and the run id. It is idempotent and safe after partial creation: it uses the IDs recorded in state.env, and for any
# resource whose ID was never recorded it falls back to the deterministic names (RDS, S3, IAM, groups) and to the tags
# Project=hrp-rds-rehearsal + RunId=<run id> (EC2/VPC objects). It touches nothing that lacks that run id.
# Usage: 90-teardown.sh <run id> [--yes]        Re-run it until it prints "teardown complete"; then run 95-verify-gone.sh <run id>.
. "$(dirname "$0")/lib.sh"
check_region_env; check_account
if [ -z "${1:-}" ]; then
  echo "Give the run id. Candidates on this machine:"; ls "$RUNS_DIR" 2>/dev/null | grep -E '^r[0-9]{10}-[0-9a-f]{6}$' || echo "  (none)"
  echo "Instances in AWS right now:"; awsr rds describe-db-instances --query "DBInstances[?starts_with(DBInstanceIdentifier,'$PROJECT-')].[DBInstanceIdentifier,DBInstanceStatus]" --output text
  die "usage: 90-teardown.sh <run id> [--yes]"
fi
use_run "$1"; [ "${2:-}" = --yes ] && ASSUME_YES=1
CUR_ACCOUNT="$ACCOUNT_ID"
mkdir -p "$RUN_DIR"; chmod 700 "$RUN_DIR"
if [ -f "$STATE" ]; then load_state; else echo "NOTE no state.env: using deterministic names and tags only"; fi
[ "$ACCOUNT_ID" = "$CUR_ACCOUNT" ] || die "this run was created in a different account; nothing was done"
DB_ID="$NAME"                                      # never trust a recorded value over the derived name for a delete
ERRS=0
TAGF=("Name=tag:Project,Values=$PROJECT" "Name=tag:RunId,Values=$RUN_ID")

union() { printf '%s\n' "$@" | tr -s '[:space:]' '\n' | grep -vE '^(|None)$' | sort -u || true; }
GONE_RE='NotFound|does not exist|NoSuchEntity|NoSuchBucket|InvalidParameterValue.*(not exist|does not)|404'
try() { # description command...
  local d="$1"; shift
  if "$@" >/dev/null 2>"$RUN_DIR/last.err"; then echo "done  $d"
  elif grep -qE "$GONE_RE" "$RUN_DIR/last.err"; then echo "gone  $d"
  else echo "FAIL  $d: $(head -c 300 "$RUN_DIR/last.err" | tr '\n' ' ')"; ERRS=$((ERRS+1)); return 1; fi
}
rds_status() {
  local o
  if o="$(awsr rds describe-db-instances --db-instance-identifier "$DB_ID" --query 'DBInstances[0].DBInstanceStatus' --output text 2>"$RUN_DIR/last.err")"; then echo "$o"
  elif grep -q DBInstanceNotFound "$RUN_DIR/last.err"; then echo absent; else echo unknown; fi
}

say "teardown of run $RUN_ID in account ...${ACCOUNT_ID: -4}, $REGION"
echo "  RDS instance : $DB_ID (resource id ${DBI_RESOURCE_ID:-not recorded}) status $(rds_status)"
echo "  deadline     : ${DEADLINE_UTC:-not recorded} ($( [ "$(date -u +%s)" -ge "$(deadline_epoch)" ] && echo PASSED || echo not yet reached ))"
echo "  runner       : ${INSTANCE_ID:-not recorded}   volume ${VOLUME_ID:-?}   vpc ${VPC_ID:-not recorded}   bucket $BUCKET"
confirm "This deletes every resource of run $RUN_ID."

# 1. the expensive resource first (do not wait for it yet) ------------------------------------------------------------------------------
say "1. RDS: request deletion (no final snapshot, no retained backups)"
st="$(rds_status)"
case "$st" in
  absent)   echo "gone  RDS $DB_ID" ;;
  deleting) echo "done  RDS $DB_ID is already deleting" ;;
  *)
    for attempt in 1 2 3; do
      if awsr rds delete-db-instance --db-instance-identifier "$DB_ID" --skip-final-snapshot --delete-automated-backups >/dev/null 2>"$RUN_DIR/last.err"; then echo "done  delete requested for $DB_ID"; break; fi
      if grep -q DBInstanceNotFound "$RUN_DIR/last.err"; then echo "gone  RDS $DB_ID"; break
      elif grep -q InvalidDBInstanceState "$RUN_DIR/last.err"; then echo "      state '$st' does not allow deletion yet; waiting for it to settle ($attempt/3)"; awsr rds wait db-instance-available --db-instance-identifier "$DB_ID" 2>/dev/null || true
      else echo "FAIL  delete $DB_ID: $(head -c 300 "$RUN_DIR/last.err" | tr '\n' ' ')"; ERRS=$((ERRS+1)); break; fi
    done ;;
esac

# 2. the runner ------------------------------------------------------------------------------------------------------------------------
say "2. runner: terminate"
IDS="$(union "${INSTANCE_ID:-}" "$(awsr ec2 describe-instances --filters "${TAGF[@]}" 'Name=instance-state-name,Values=pending,running,stopping,stopped,shutting-down' --query 'Reservations[].Instances[].InstanceId' --output text 2>/dev/null)")"
if [ -n "$IDS" ]; then
  try "terminate $(echo $IDS)" awsr ec2 terminate-instances --instance-ids $IDS || true
  try "wait terminated" awsr ec2 wait instance-terminated --instance-ids $IDS || true
else echo "gone  no runner instance"; fi

# 3. wait for the database ---------------------------------------------------------------------------------------------------------------
say "3. RDS: wait until it is gone"
if [ "$(rds_status)" != absent ]; then
  awsr rds wait db-instance-deleted --db-instance-identifier "$DB_ID" 2>/dev/null || true
  [ "$(rds_status)" = absent ] && echo "gone  RDS $DB_ID" || { echo "FAIL  RDS $DB_ID still exists (status $(rds_status)); re-run this script"; ERRS=$((ERRS+1)); }
fi

# 4. groups that depend on the database ---------------------------------------------------------------------------------------------------
say "4. DB parameter group and DB subnet group"
if [ "$(rds_status)" = absent ]; then
  try "parameter group $PGROUP" awsr rds delete-db-parameter-group --db-parameter-group-name "$PGROUP" || true
  try "subnet group $DBSUBNETGRP" awsr rds delete-db-subnet-group --db-subnet-group-name "$DBSUBNETGRP" || true
else echo "skip  (database still present)"; fi

# 5. bucket -------------------------------------------------------------------------------------------------------------------------------
say "5. S3 bucket (objects, then bucket)"
try "bucket $BUCKET" awsr s3 rb "s3://$BUCKET" --force || true

# 6. IAM ----------------------------------------------------------------------------------------------------------------------------------
say "6. IAM instance profile and role"
try "remove role from profile" awsr iam remove-role-from-instance-profile --instance-profile-name "$PROFILE_NAME" --role-name "$ROLE_NAME" || true
try "delete instance profile $PROFILE_NAME" awsr iam delete-instance-profile --instance-profile-name "$PROFILE_NAME" || true
try "detach SSM policy" awsr iam detach-role-policy --role-name "$ROLE_NAME" --policy-arn arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore || true
try "delete inline policy" awsr iam delete-role-policy --role-name "$ROLE_NAME" --policy-name "$NAME-inline" || true
try "delete role $ROLE_NAME" awsr iam delete-role --role-name "$ROLE_NAME" || true

# 7. network ------------------------------------------------------------------------------------------------------------------------------
say "7. network"
VPCS="$(union "${VPC_ID:-}" "$(awsr ec2 describe-vpcs --filters "${TAGF[@]}" --query 'Vpcs[].VpcId' --output text 2>/dev/null)")"
if [ -z "$VPCS" ]; then echo "gone  no VPC"; fi
for V in $VPCS; do
  echo "   VPC $V: waiting for network interfaces to be released (the runner's and the database's)"
  for i in $(seq 1 60); do
    n="$(awsr ec2 describe-network-interfaces --filters "Name=vpc-id,Values=$V" --query 'length(NetworkInterfaces)' --output text 2>/dev/null || echo 0)"
    [ "$n" = 0 ] && break; sleep 15
  done
  [ "$n" = 0 ] || echo "WARN  $n network interface(s) still in $V; the deletes below may fail: re-run later"
  SGS="$(union "${SG_RUNNER:-}" "${SG_DB:-}" "$(awsr ec2 describe-security-groups --filters "${TAGF[@]}" --query 'SecurityGroups[].GroupId' --output text 2>/dev/null)")"
  for sg in $SGS; do   # the two groups reference each other: drop those rules first
    ids="$(awsr ec2 describe-security-group-rules --filters "Name=group-id,Values=$sg" --query 'SecurityGroupRules[?ReferencedGroupInfo!=`null` && IsEgress==`false`].SecurityGroupRuleId' --output text 2>/dev/null)"
    [ -n "$ids" ] && [ "$ids" != None ] && try "revoke inbound references on $sg" awsr ec2 revoke-security-group-ingress --group-id "$sg" --security-group-rule-ids $ids || true
    ids="$(awsr ec2 describe-security-group-rules --filters "Name=group-id,Values=$sg" --query 'SecurityGroupRules[?ReferencedGroupInfo!=`null` && IsEgress==`true`].SecurityGroupRuleId' --output text 2>/dev/null)"
    [ -n "$ids" ] && [ "$ids" != None ] && try "revoke outbound references on $sg" awsr ec2 revoke-security-group-egress --group-id "$sg" --security-group-rule-ids $ids || true
  done
  for sg in $SGS; do try "delete security group $sg" awsr ec2 delete-security-group --group-id "$sg" || true; done
  RTS="$(union "${RT_PUB:-}" "${RT_PRIV:-}" "$(awsr ec2 describe-route-tables --filters "${TAGF[@]}" --query 'RouteTables[].RouteTableId' --output text 2>/dev/null)")"
  for rt in $RTS; do
    for a in $(awsr ec2 describe-route-tables --route-table-ids "$rt" --query 'RouteTables[0].Associations[?Main==`false`].RouteTableAssociationId' --output text 2>/dev/null | tr -s '[:space:]' ' '); do
      [ "$a" = None ] || try "disassociate $a" awsr ec2 disassociate-route-table --association-id "$a" || true
    done
    try "delete route table $rt" awsr ec2 delete-route-table --route-table-id "$rt" || true
  done
  SNS="$(union "${SUBNET_PUB:-}" "${SUBNET_PRIV_A:-}" "${SUBNET_PRIV_B:-}" "$(awsr ec2 describe-subnets --filters "${TAGF[@]}" --query 'Subnets[].SubnetId' --output text 2>/dev/null)")"
  for sn in $SNS; do try "delete subnet $sn" awsr ec2 delete-subnet --subnet-id "$sn" || true; done
  IGWS="$(union "${IGW_ID:-}" "$(awsr ec2 describe-internet-gateways --filters "${TAGF[@]}" --query 'InternetGateways[].InternetGatewayId' --output text 2>/dev/null)")"
  for g in $IGWS; do
    try "detach internet gateway $g" awsr ec2 detach-internet-gateway --internet-gateway-id "$g" --vpc-id "$V" || true
    try "delete internet gateway $g" awsr ec2 delete-internet-gateway --internet-gateway-id "$g" || true
  done
  try "delete VPC $V" awsr ec2 delete-vpc --vpc-id "$V" || true
done

# 8. local secrets --------------------------------------------------------------------------------------------------------------------------
rm -f "$RUN_DIR/master.pw" "$RUN_DIR/userdata.sh" "$RUN_DIR/last.err"   # state.env (IDs only) and reports are kept for 95-verify-gone.sh and billing
say "local secrets removed (master.pw); IDs are kept in $STATE"

if [ "$ERRS" -eq 0 ]; then say "teardown complete: $RUN_ID"; echo "NEXT: bash ops/rds-rehearsal/95-verify-gone.sh $RUN_ID"; exit 0; fi
die "$ERRS step(s) failed. Re-run: bash ops/rds-rehearsal/90-teardown.sh $RUN_ID   (it is idempotent). If RDS is the problem, use the standalone delete in docs/rds-rehearsal-runbook.md"
