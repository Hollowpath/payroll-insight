#!/usr/bin/env bash
# TEARDOWN of the hosted demo. Independent of the host, the agent session and the other scripts: it needs only the AWS CLI, the owner's credentials,
# EXPECTED_ACCOUNT_ID and the run id. Idempotent and safe after partial creation: it uses the IDs recorded in state.env and, for anything whose ID was never
# recorded, the deterministic names and the tags Project=hrp-demo + RunId=<run id>. It touches nothing that lacks that run id.
# Usage: 90-teardown.sh <run id> [--yes] [--keep-snapshots]     Re-run it until it prints "teardown complete"; then run 95-verify-gone.sh <run id>.
#   --keep-snapshots  keep the manual RDS snapshot(s) and EBS snapshot(s) of the run (the owner's choice, plan decision 5; they bill after the instance is gone:
#                     about USD 0.095 per GB-month for RDS and 0.05 for EBS). The default deletes them, with the rest.
# Order: snapshots decision, RDS delete requested (the expensive line), Cognito, host + Elastic IP + data volume, RDS gone, groups, bucket, IAM, network, local secrets.
. "$(dirname "$0")/lib.sh"
check_region_env; check_account
if [ -z "${1:-}" ]; then
  echo "Give the run id. Candidates on this machine:"; ls "$RUNS_DIR" 2>/dev/null | grep -E '^d[0-9]{10}-[0-9a-f]{6}$' || echo "  (none)"
  echo "Databases in AWS right now:"; awsr rds describe-db-instances --query "DBInstances[?starts_with(DBInstanceIdentifier,'$PROJECT-')].[DBInstanceIdentifier,DBInstanceStatus]" --output text
  die "usage: 90-teardown.sh <run id> [--yes] [--keep-snapshots]"
fi
use_run "$1"; shift
KEEP=no
for a in "$@"; do case "$a" in --yes) ASSUME_YES=1;; --keep-snapshots) KEEP=yes;; *) die "unknown option $a";; esac; done
CUR_ACCOUNT="$ACCOUNT_ID"
mkdir -p "$RUN_DIR"; chmod 700 "$RUN_DIR"
if [ -f "$STATE" ]; then load_state; else echo "NOTE no state.env: using deterministic names and tags only"; fi
[ "$ACCOUNT_ID" = "$CUR_ACCOUNT" ] || die "this run was created in a different account; nothing was done"
DB_ID="$NAME"                                      # never trust a recorded value over the derived name for a delete
ERRS=0
TAGF=("Name=tag:Project,Values=$PROJECT" "Name=tag:RunId,Values=$RUN_ID")
union() { printf '%s\n' "$@" | tr -s '[:space:]' '\n' | grep -vE '^(|None)$' | sort -u || true; }
GONE_RE='NotFound|does not exist|NoSuchEntity|NoSuchBucket|ResourceNotFoundException|InvalidParameterValue.*(not exist|does not)|404'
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
echo "  deadline     : ${DEADLINE_UTC:-not recorded} ($( [ "$(date -u +%s)" -ge "$(deadline_epoch 2>/dev/null || echo 0)" ] && echo PASSED || echo not yet reached ))"
echo "  host         : ${INSTANCE_ID:-not recorded}   data volume ${DATA_VOLUME_ID:-?}   Elastic IP ${ELASTIC_IP:-?}   vpc ${VPC_ID:-not recorded}   bucket $BUCKET"
echo "  Cognito pool : ${COGNITO_POOL_ID:-not recorded}"
echo "  snapshots    : $([ "$KEEP" = yes ] && echo 'KEPT (--keep-snapshots)' || echo 'DELETED (default)')"
confirm "This deletes every resource of run $RUN_ID."

# 0. snapshots (the owner's decision, made before the database goes) ------------------------------------------------------------------
say "0. snapshots of this run ($([ "$KEEP" = yes ] && echo kept || echo deleted))"
RSNAPS="$(awsr rds describe-db-snapshots --db-instance-identifier "$DB_ID" --snapshot-type manual --query 'DBSnapshots[].DBSnapshotIdentifier' --output text 2>/dev/null | tr -d '\r')"
ESNAPS="$(awsr ec2 describe-snapshots --owner-ids self --filters "${TAGF[@]}" --query 'Snapshots[].SnapshotId' --output text 2>/dev/null | tr -d '\r')"
if [ "$KEEP" = yes ]; then
  echo "kept  RDS snapshots: $(echo $RSNAPS | tr '\t' ' ')   EBS snapshots: $(echo $ESNAPS | tr '\t' ' ')"; rec SNAPSHOTS_KEPT yes
else
  for s in $(union "$RSNAPS"); do try "RDS snapshot $s" awsr rds delete-db-snapshot --db-snapshot-identifier "$s" || true; done
  for s in $(union "${BACKUP_EBS_SNAPSHOT:-}" "$ESNAPS"); do try "EBS snapshot $s" awsr ec2 delete-snapshot --snapshot-id "$s" || true; done
fi

# 1. the expensive resource first (do not wait for it yet) ------------------------------------------------------------------------------
say "1. RDS: request deletion (no final snapshot, no retained automated backups)"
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

# 2. Cognito (reverse of creation; the spike's order) ---------------------------------------------------------------------------------------
say "2. Cognito: domain, branding, app client, user, pool"
POOL="${COGNITO_POOL_ID:-$(awsr cognito-idp list-user-pools --max-results 60 --query "UserPools[?Name=='$NAME'].Id | [0]" --output text 2>/dev/null | tr -d '\r')}"
if [ -z "$POOL" ] || [ "$POOL" = None ]; then echo "gone  no Cognito pool"; else
  # A pool cannot be deleted while a domain is attached. If the prefix was never recorded (the launch stopped between creating the domain and writing it down), ask Cognito which domain
  # is attached to THIS pool and delete that one. Only a plain prefix is acted on; a value that is not one is reported and the pool is left for a person to look at.
  DOM="${COGNITO_DOMAIN_PREFIX:-}"; POOL_DELETABLE=1
  if [ -z "$DOM" ]; then
    DOM="$(awsr cognito-idp describe-user-pool --user-pool-id "$POOL" --query UserPool.Domain --output text 2>/dev/null | tr -d '\r')" || DOM=""
    [ "$DOM" != None ] || DOM=""
    if [ -n "$DOM" ] && ! [[ "$DOM" =~ ^[a-z0-9-]{1,63}$ ]]; then echo "FAIL  the pool has a domain that is not a plain prefix; delete it by hand, then re-run"; ERRS=$((ERRS+1)); DOM=""; POOL_DELETABLE=0
    elif [ -n "$DOM" ]; then echo "      the domain prefix was not recorded; found $DOM attached to the pool"; fi
  fi
  if [ -n "$DOM" ]; then try "domain $DOM" awsr cognito-idp delete-user-pool-domain --user-pool-id "$POOL" --domain "$DOM" || POOL_DELETABLE=0; fi
  [ -z "${COGNITO_BRANDING_ID:-}" ] || try "managed login branding" awsr cognito-idp delete-managed-login-branding --user-pool-id "$POOL" --managed-login-branding-id "$COGNITO_BRANDING_ID" || true
  [ -z "${COGNITO_CLIENT_ID:-}" ] || try "app client" awsr cognito-idp delete-user-pool-client --user-pool-id "$POOL" --client-id "$COGNITO_CLIENT_ID" || true
  # In an email-sign-in run the stable identifier (sub) was recorded and is what the admin call takes; the email is only the browser sign-in name. Default runs use the username.
  [ -z "${COGNITO_USER_NAME:-}" ] || try "user $COGNITO_USER_NAME" awsr cognito-idp admin-delete-user --user-pool-id "$POOL" --username "${COGNITO_USER_SUB:-$COGNITO_USER_NAME}" || true
  [ -z "${COGNITO_OFFICER_USER:-}" ] || try "user $COGNITO_OFFICER_USER" awsr cognito-idp admin-delete-user --user-pool-id "$POOL" --username "${COGNITO_OFFICER_USER_SUB:-$COGNITO_OFFICER_USER}" || true
  [ -z "${COGNITO_EMPLOYEE_USER:-}" ] || try "user $COGNITO_EMPLOYEE_USER" awsr cognito-idp admin-delete-user --user-pool-id "$POOL" --username "$COGNITO_EMPLOYEE_USER" || true
  if [ "$POOL_DELETABLE" = 1 ]; then try "user pool $POOL" awsr cognito-idp delete-user-pool --user-pool-id "$POOL" || true
  else echo "skip  user pool $POOL (a domain is still attached; fix the FAIL line above and re-run)"; fi
fi

# 3. the host, its address and the data volume ------------------------------------------------------------------------------------------------
say "3. host: terminate; Elastic IP: release; payslip data volume: delete"
IDS="$(union "${INSTANCE_ID:-}" "$(awsr ec2 describe-instances --filters "${TAGF[@]}" 'Name=instance-state-name,Values=pending,running,stopping,stopped,shutting-down' --query 'Reservations[].Instances[].InstanceId' --output text 2>/dev/null)")"
if [ -n "$IDS" ]; then
  try "terminate $(echo $IDS)" awsr ec2 terminate-instances --instance-ids $IDS || true
  try "wait terminated" awsr ec2 wait instance-terminated --instance-ids $IDS || true
else echo "gone  no host instance"; fi
[ -z "${EIP_ASSOC:-}" ] || try "disassociate Elastic IP" awsr ec2 disassociate-address --association-id "$EIP_ASSOC" || true
for a in $(union "${EIP_ALLOC:-}" "$(awsr ec2 describe-addresses --filters "${TAGF[@]}" --query 'Addresses[].AllocationId' --output text 2>/dev/null)"); do try "release Elastic IP $a" awsr ec2 release-address --allocation-id "$a" || true; done
for v in $(union "${DATA_VOLUME_ID:-}" "$(awsr ec2 describe-volumes --filters "${TAGF[@]}" --query 'Volumes[].VolumeId' --output text 2>/dev/null)"); do
  awsr ec2 wait volume-available --volume-ids "$v" 2>/dev/null || true
  try "delete data volume $v" awsr ec2 delete-volume --volume-id "$v" || true
done

# 4. wait for the database ---------------------------------------------------------------------------------------------------------------
say "4. RDS: wait until it is gone"
if [ "$(rds_status)" != absent ]; then
  awsr rds wait db-instance-deleted --db-instance-identifier "$DB_ID" 2>/dev/null || true
  [ "$(rds_status)" = absent ] && echo "gone  RDS $DB_ID" || { echo "FAIL  RDS $DB_ID still exists (status $(rds_status)); re-run this script"; ERRS=$((ERRS+1)); }
fi
say "5. DB parameter group and DB subnet group"
if [ "$(rds_status)" = absent ]; then
  try "parameter group $PGROUP" awsr rds delete-db-parameter-group --db-parameter-group-name "$PGROUP" || true
  try "subnet group $DBSUBNETGRP" awsr rds delete-db-subnet-group --db-subnet-group-name "$DBSUBNETGRP" || true
else echo "skip  (database still present)"; fi

say "6. S3 bucket (objects, then bucket)"
try "bucket $BUCKET" awsr s3 rb "s3://$BUCKET" --force || true

say "7. IAM instance profile and role"
try "remove role from profile" awsr iam remove-role-from-instance-profile --instance-profile-name "$PROFILE_NAME" --role-name "$ROLE_NAME" || true
try "delete instance profile $PROFILE_NAME" awsr iam delete-instance-profile --instance-profile-name "$PROFILE_NAME" || true
try "detach SSM policy" awsr iam detach-role-policy --role-name "$ROLE_NAME" --policy-arn arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore || true
try "delete inline policy" awsr iam delete-role-policy --role-name "$ROLE_NAME" --policy-name "$NAME-inline" || true
try "delete invitation policy" awsr iam delete-role-policy --role-name "$ROLE_NAME" --policy-name "$INVITE_POLICY_NAME" || true   # by derived name: also after a partial launch, whether or not it was recorded
try "delete role $ROLE_NAME" awsr iam delete-role --role-name "$ROLE_NAME" || true

say "8. network"
VPCS="$(union "${VPC_ID:-}" "$(awsr ec2 describe-vpcs --filters "${TAGF[@]}" --query 'Vpcs[].VpcId' --output text 2>/dev/null)")"
if [ -z "$VPCS" ]; then echo "gone  no VPC"; fi
for V in $VPCS; do
  echo "   VPC $V: waiting for network interfaces to be released (the host's and the database's)"
  for i in $(seq 1 "${ENI_WAIT_ATTEMPTS:-60}"); do
    n="$(awsr ec2 describe-network-interfaces --filters "Name=vpc-id,Values=$V" --query 'length(NetworkInterfaces)' --output text 2>/dev/null || echo 0)"
    [ "$n" = 0 ] && break; sleep "${ENI_WAIT_SECONDS:-15}"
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

# local secrets: the master password, the Cognito client secret and Admin password, the instance user data. state.env (IDs only) and reports stay for 95 and billing.
rm -rf "$RUN_DIR/master.pw" "$RUN_DIR/userdata.sh" "$RUN_DIR/last.err" "$RUN_DIR/private"
say "local secrets removed (master.pw, private/); IDs are kept in $STATE"
if [ "${CERT_METHOD_USED:-}" = local-ca ]; then
  echo "YOURS TO DO (local-ca, no DNS record exists): on the viewing PC remove the hosts line for ${DEMO_HOST_NAME:-the demo host} and the demo CA from your Windows trust store (local-ca.sh commands prints section C), then: bash ops/hosted-demo/local-ca.sh wipe <your CA dir> --yes (this deletes the CA key)."
else
echo "YOURS TO DO: delete the DNS record for ${DEMO_HOST_NAME:-the demo host} (and any _acme-challenge TXT record), and delete the certificate files you obtained for DNS-01 from your machine."
fi

if [ "$ERRS" -eq 0 ]; then say "teardown complete: $RUN_ID"; echo "NEXT: bash ops/hosted-demo/95-verify-gone.sh $RUN_ID"; exit 0; fi
die "$ERRS step(s) failed. Re-run: bash ops/hosted-demo/90-teardown.sh $RUN_ID   (it is idempotent). If RDS is the problem: aws rds delete-db-instance --db-instance-identifier $DB_ID --skip-final-snapshot --delete-automated-backups"
