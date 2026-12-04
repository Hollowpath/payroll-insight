#!/usr/bin/env bash
# READ-ONLY. Verifies deletion by resource ID (from state.env) and by the deterministic names, then sweeps by tag. Run it right after teardown and again after
# 24 hours (docs/hosted-demo-runbook.md, section 9). Prints PASS/FAIL lines. Snapshots kept on purpose (--keep-snapshots) are reported as INFO, not as failures.
# Usage: 95-verify-gone.sh <run id>
. "$(dirname "$0")/lib.sh"
check_region_env; check_account
[ -n "${1:-}" ] || die "usage: 95-verify-gone.sh <run id>"
use_run "$1"; CUR_ACCOUNT="$ACCOUNT_ID"
[ -f "$STATE" ] && load_state || echo "NOTE no state.env: checking deterministic names and tags only"
[ "$ACCOUNT_ID" = "$CUR_ACCOUNT" ] || die "this run belongs to a different account"
mkdir -p "$RUN_DIR"; FAILS=0
GONE_RE='NotFound|does not exist|NoSuchEntity|NoSuchBucket|ResourceNotFoundException|404'
gone() { # description command...   pass = the API says not found, or a listing is empty/terminated
  local d="$1" out; shift
  if out="$("$@" 2>"$RUN_DIR/last.err")"; then
    case "$out" in ""|None|terminated|deleted) echo "PASS $d";; *) echo "FAIL $d still present: $out"; FAILS=$((FAILS+1));; esac
  elif grep -qE "$GONE_RE" "$RUN_DIR/last.err"; then echo "PASS $d (not found)"
  else echo "FAIL $d: could not verify: $(head -c 200 "$RUN_DIR/last.err" | tr '\n' ' ')"; FAILS=$((FAILS+1)); fi
}

say "RDS (by identifier and by DbiResourceId)"
gone "db instance $DB_ID" awsr rds describe-db-instances --db-instance-identifier "$DB_ID" --query 'DBInstances[0].DBInstanceStatus' --output text
[ -z "${DBI_RESOURCE_ID:-}" ] || gone "db resource id $DBI_RESOURCE_ID" awsr rds describe-db-instances --query "DBInstances[?DbiResourceId=='$DBI_RESOURCE_ID'].DBInstanceIdentifier" --output text
if [ "${SNAPSHOTS_KEPT:-}" = yes ]; then echo "INFO snapshots were kept on purpose: $(awsr rds describe-db-snapshots --db-instance-identifier "$DB_ID" --snapshot-type manual --query 'DBSnapshots[].DBSnapshotIdentifier' --output text 2>/dev/null | tr '\t' ' ') (they bill until you delete them)"
else gone "manual snapshots of $DB_ID" awsr rds describe-db-snapshots --db-instance-identifier "$DB_ID" --snapshot-type manual --query 'DBSnapshots[].DBSnapshotIdentifier' --output text; fi
[ -z "${DBI_RESOURCE_ID:-}" ] || gone "automated backups of $DBI_RESOURCE_ID" awsr rds describe-db-instance-automated-backups --dbi-resource-id "$DBI_RESOURCE_ID" --query 'DBInstanceAutomatedBackups[].DBInstanceAutomatedBackupsArn' --output text
gone "parameter group $PGROUP" awsr rds describe-db-parameter-groups --db-parameter-group-name "$PGROUP" --query 'DBParameterGroups[0].DBParameterGroupName' --output text
gone "subnet group $DBSUBNETGRP" awsr rds describe-db-subnet-groups --db-subnet-group-name "$DBSUBNETGRP" --query 'DBSubnetGroups[0].DBSubnetGroupName' --output text

say "Cognito (by ID)"
if [ -n "${COGNITO_POOL_ID:-}" ]; then
  gone "user pool $COGNITO_POOL_ID" awsr cognito-idp describe-user-pool --user-pool-id "$COGNITO_POOL_ID" --query 'UserPool.Id' --output text
  [ -z "${COGNITO_CLIENT_ID:-}" ] || gone "app client $COGNITO_CLIENT_ID" awsr cognito-idp describe-user-pool-client --user-pool-id "$COGNITO_POOL_ID" --client-id "$COGNITO_CLIENT_ID" --query 'UserPoolClient.ClientId' --output text
  [ -z "${COGNITO_DOMAIN_PREFIX:-}" ] || gone "domain $COGNITO_DOMAIN_PREFIX" awsr cognito-idp describe-user-pool-domain --domain "$COGNITO_DOMAIN_PREFIX" --query 'DomainDescription.UserPoolId' --output text
else gone "any user pool named $NAME" awsr cognito-idp list-user-pools --max-results 60 --query "UserPools[?Name=='$NAME'].Id" --output text; fi

say "EC2, address, volumes and network (by ID)"
[ -z "${INSTANCE_ID:-}" ]  || gone "host $INSTANCE_ID" awsr ec2 describe-instances --instance-ids "$INSTANCE_ID" --query 'Reservations[0].Instances[0].State.Name' --output text
[ -z "${EIP_ALLOC:-}" ]    || gone "Elastic IP $EIP_ALLOC" awsr ec2 describe-addresses --allocation-ids "$EIP_ALLOC" --query 'Addresses[0].AllocationId' --output text
[ -z "${VOLUME_ID:-}" ]    || gone "root volume $VOLUME_ID" awsr ec2 describe-volumes --volume-ids "$VOLUME_ID" --query 'Volumes[0].VolumeId' --output text
[ -z "${DATA_VOLUME_ID:-}" ] || gone "payslip data volume $DATA_VOLUME_ID" awsr ec2 describe-volumes --volume-ids "$DATA_VOLUME_ID" --query 'Volumes[0].VolumeId' --output text
[ -z "${ENI_ID:-}" ]       || gone "network interface $ENI_ID" awsr ec2 describe-network-interfaces --network-interface-ids "$ENI_ID" --query 'NetworkInterfaces[0].NetworkInterfaceId' --output text
if [ "${SNAPSHOTS_KEPT:-}" = yes ]; then echo "INFO EBS snapshots kept on purpose: $(awsr ec2 describe-snapshots --owner-ids self --filters "Name=tag:RunId,Values=$RUN_ID" --query 'Snapshots[].SnapshotId' --output text 2>/dev/null | tr '\t' ' ')"
else gone "EBS snapshots of the run" awsr ec2 describe-snapshots --owner-ids self --filters "Name=tag:RunId,Values=$RUN_ID" --query 'Snapshots[].SnapshotId' --output text; fi
for pair in "SG_RUNNER:describe-security-groups:--group-ids:SecurityGroups[0].GroupId" "SG_DB:describe-security-groups:--group-ids:SecurityGroups[0].GroupId" \
            "SUBNET_PUB:describe-subnets:--subnet-ids:Subnets[0].SubnetId" "SUBNET_PRIV_A:describe-subnets:--subnet-ids:Subnets[0].SubnetId" "SUBNET_PRIV_B:describe-subnets:--subnet-ids:Subnets[0].SubnetId" \
            "RT_PUB:describe-route-tables:--route-table-ids:RouteTables[0].RouteTableId" "RT_PRIV:describe-route-tables:--route-table-ids:RouteTables[0].RouteTableId" \
            "IGW_ID:describe-internet-gateways:--internet-gateway-ids:InternetGateways[0].InternetGatewayId" "VPC_ID:describe-vpcs:--vpc-ids:Vpcs[0].VpcId"; do
  IFS=: read -r var call flag q <<<"$pair"; val="${!var:-}"
  [ -z "$val" ] || gone "$var $val" awsr ec2 "$call" "$flag" "$val" --query "$q" --output text
done
gone "any instance still tagged for this run" awsr ec2 describe-instances --filters "Name=tag:RunId,Values=$RUN_ID" 'Name=instance-state-name,Values=pending,running,stopping,stopped,shutting-down' --query 'Reservations[].Instances[].InstanceId' --output text
gone "any Elastic IP still tagged for this run" awsr ec2 describe-addresses --filters "Name=tag:RunId,Values=$RUN_ID" --query 'Addresses[].AllocationId' --output text
gone "any VPC still tagged for this run" awsr ec2 describe-vpcs --filters "Name=tag:RunId,Values=$RUN_ID" --query 'Vpcs[].VpcId' --output text

say "S3 and IAM (by name)"
gone "bucket $BUCKET" awsr s3api head-bucket --bucket "$BUCKET"
gone "role $ROLE_NAME" awsr iam get-role --role-name "$ROLE_NAME" --query 'Role.RoleName' --output text
gone "instance profile $PROFILE_NAME" awsr iam get-instance-profile --instance-profile-name "$PROFILE_NAME" --query 'InstanceProfile.InstanceProfileName' --output text

say "tag sweep across services (the tagging API can lag by minutes; a terminated instance can stay listed for about an hour)"
LEFT="$(awsr resourcegroupstaggingapi get-resources --tag-filters "Key=RunId,Values=$RUN_ID" --query 'ResourceTagMappingList[].ResourceARN' --output text 2>"$RUN_DIR/last.err" || true)"
if [ -z "$LEFT" ] || [ "$LEFT" = None ]; then echo "PASS no resource still tagged RunId=$RUN_ID"; else echo "WARN still tagged (re-check later; confirm by ID above): $LEFT" | tr '\t' ' '; fi
echo "INFO still yours to confirm: the DNS record for ${DEMO_HOST_NAME:-the demo host} is deleted (not an AWS resource of this run unless you used Route 53)."

[ "$FAILS" -eq 0 ] && { say "verified by ID and name: nothing of run $RUN_ID remains. Repeat after 24 hours, then do the billing checks."; exit 0; }
die "$FAILS item(s) not verified gone; re-run 90-teardown.sh $RUN_ID, then this script"
