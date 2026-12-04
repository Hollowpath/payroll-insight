#!/usr/bin/env bash
# READ-ONLY. Verifies deletion by resource ID (from state.env) and by the deterministic names, then sweeps by tag. Run it right after
# teardown and again after 24 hours (see docs/rds-rehearsal-runbook.md, "After teardown"). Prints PASS/FAIL lines.
# Usage: 95-verify-gone.sh <run id>
. "$(dirname "$0")/lib.sh"
check_region_env; check_account
[ -n "${1:-}" ] || die "usage: 95-verify-gone.sh <run id>"
use_run "$1"; CUR_ACCOUNT="$ACCOUNT_ID"
[ -f "$STATE" ] && load_state || echo "NOTE no state.env: checking deterministic names and tags only"
[ "$ACCOUNT_ID" = "$CUR_ACCOUNT" ] || die "this run belongs to a different account"
mkdir -p "$RUN_DIR"; FAILS=0
GONE_RE='NotFound|does not exist|NoSuchEntity|NoSuchBucket|404'

gone() { # description command...   pass = the API says not found, or a listing is empty/terminated
  local d="$1" out; shift
  if out="$("$@" 2>"$RUN_DIR/last.err")"; then
    case "$out" in ""|None|terminated|deleted) echo "PASS $d";; *) echo "FAIL $d still present: $out"; FAILS=$((FAILS+1));; esac
  elif grep -qE "$GONE_RE" "$RUN_DIR/last.err"; then echo "PASS $d (not found)"
  else echo "FAIL $d: could not verify: $(head -c 200 "$RUN_DIR/last.err" | tr '\n' ' ')"; FAILS=$((FAILS+1)); fi
}

say "RDS (by identifier and by DbiResourceId)"
gone "db instance $DB_ID" awsr rds describe-db-instances --db-instance-identifier "$DB_ID" --query 'DBInstances[0].DBInstanceStatus' --output text
if [ -n "${DBI_RESOURCE_ID:-}" ]; then gone "db resource id $DBI_RESOURCE_ID" awsr rds describe-db-instances --query "DBInstances[?DbiResourceId=='$DBI_RESOURCE_ID'].DBInstanceIdentifier" --output text; fi
gone "snapshots of $DB_ID" awsr rds describe-db-snapshots --db-instance-identifier "$DB_ID" --query 'DBSnapshots[].DBSnapshotIdentifier' --output text
if [ -n "${DBI_RESOURCE_ID:-}" ]; then gone "automated backups of $DBI_RESOURCE_ID" awsr rds describe-db-instance-automated-backups --dbi-resource-id "$DBI_RESOURCE_ID" --query 'DBInstanceAutomatedBackups[].DBInstanceAutomatedBackupsArn' --output text; fi
gone "parameter group $PGROUP" awsr rds describe-db-parameter-groups --db-parameter-group-name "$PGROUP" --query 'DBParameterGroups[0].DBParameterGroupName' --output text
gone "subnet group $DBSUBNETGRP" awsr rds describe-db-subnet-groups --db-subnet-group-name "$DBSUBNETGRP" --query 'DBSubnetGroups[0].DBSubnetGroupName' --output text

say "EC2 and network (by ID)"
[ -n "${INSTANCE_ID:-}" ] && gone "runner $INSTANCE_ID" awsr ec2 describe-instances --instance-ids "$INSTANCE_ID" --query 'Reservations[0].Instances[0].State.Name' --output text
[ -n "${VOLUME_ID:-}" ]   && gone "volume $VOLUME_ID" awsr ec2 describe-volumes --volume-ids "$VOLUME_ID" --query 'Volumes[0].VolumeId' --output text
[ -n "${ENI_ID:-}" ]      && gone "network interface $ENI_ID" awsr ec2 describe-network-interfaces --network-interface-ids "$ENI_ID" --query 'NetworkInterfaces[0].NetworkInterfaceId' --output text
for pair in "SG_RUNNER:describe-security-groups:--group-ids:SecurityGroups[0].GroupId" "SG_DB:describe-security-groups:--group-ids:SecurityGroups[0].GroupId" \
            "SUBNET_PUB:describe-subnets:--subnet-ids:Subnets[0].SubnetId" "SUBNET_PRIV_A:describe-subnets:--subnet-ids:Subnets[0].SubnetId" "SUBNET_PRIV_B:describe-subnets:--subnet-ids:Subnets[0].SubnetId" \
            "RT_PUB:describe-route-tables:--route-table-ids:RouteTables[0].RouteTableId" "RT_PRIV:describe-route-tables:--route-table-ids:RouteTables[0].RouteTableId" \
            "IGW_ID:describe-internet-gateways:--internet-gateway-ids:InternetGateways[0].InternetGatewayId" "VPC_ID:describe-vpcs:--vpc-ids:Vpcs[0].VpcId"; do
  IFS=: read -r var call flag q <<<"$pair"; val="${!var:-}"
  [ -n "$val" ] && gone "$var $val" awsr ec2 "$call" "$flag" "$val" --query "$q" --output text
done
gone "any instance still tagged for this run" awsr ec2 describe-instances --filters "Name=tag:RunId,Values=$RUN_ID" 'Name=instance-state-name,Values=pending,running,stopping,stopped,shutting-down' --query 'Reservations[].Instances[].InstanceId' --output text
gone "any VPC still tagged for this run" awsr ec2 describe-vpcs --filters "Name=tag:RunId,Values=$RUN_ID" --query 'Vpcs[].VpcId' --output text

say "S3 and IAM (by name)"
gone "bucket $BUCKET" awsr s3api head-bucket --bucket "$BUCKET"
gone "role $ROLE_NAME" awsr iam get-role --role-name "$ROLE_NAME" --query 'Role.RoleName' --output text
gone "instance profile $PROFILE_NAME" awsr iam get-instance-profile --instance-profile-name "$PROFILE_NAME" --query 'InstanceProfile.InstanceProfileName' --output text

say "tag sweep across services (the tagging API can lag by minutes; a terminated instance can stay listed for about an hour)"
LEFT="$(awsr resourcegroupstaggingapi get-resources --tag-filters "Key=RunId,Values=$RUN_ID" --query 'ResourceTagMappingList[].ResourceARN' --output text 2>"$RUN_DIR/last.err" || true)"
if [ -z "$LEFT" ] || [ "$LEFT" = None ]; then echo "PASS no resource still tagged RunId=$RUN_ID"; else echo "WARN still tagged (re-check later; confirm by ID above): $LEFT" | tr '\t' ' '; fi

say "audit evidence (CloudTrail management events, last 90 days)"
echo "INFO DeleteDBInstance events for $DB_ID: $(awsr cloudtrail lookup-events --lookup-attributes "AttributeKey=ResourceName,AttributeValue=$DB_ID" --query "Events[?EventName=='DeleteDBInstance'].EventTime" --output text 2>/dev/null | tr '\t' ' ')"

[ "$FAILS" -eq 0 ] && { say "verified by ID and name: nothing of run $RUN_ID remains. Repeat after 24 hours, then do the billing checks."; exit 0; }
die "$FAILS item(s) not verified gone; re-run 90-teardown.sh $RUN_ID, then this script"
