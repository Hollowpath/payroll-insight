#!/usr/bin/env bash
# READ-ONLY verification of the network and the private-database properties of the plan (section 2a). Run it after 10-create.sh and
# again just before teardown. Prints PASS/FAIL lines with names and counts only.
. "$(dirname "$0")/lib.sh"
check_region_env; check_account
pick_run "${1:-}"; load_state
[ "$ACCOUNT_ID" = "$EXPECTED_ACCOUNT_ID" ] || die "this run belongs to a different account"
FAILS=0
chk() { # description actual expected
  set -- "$1" "$(printf "%s" "$2" | tr -d "\r")" "$3"
  if [ "$2" = "$3" ]; then echo "PASS $1"; else echo "FAIL $1 (got '$2', expected '$3')"; FAILS=$((FAILS+1)); fi
}

say "runner security group: no inbound rule; outbound only TCP 443 (internet) and TCP 5432 (database group)"
chk "runner inbound rule count" "$(awsr ec2 describe-security-groups --group-ids "$SG_RUNNER" --query 'length(SecurityGroups[0].IpPermissions)' --output text)" 0
EGR="$(awsr ec2 describe-security-groups --group-ids "$SG_RUNNER" --query 'SecurityGroups[0].IpPermissionsEgress[].[IpProtocol,FromPort,ToPort,length(IpRanges),UserIdGroupPairs[0].GroupId]' --output text | tr '\t' ' ' | sort | tr '\n' ';')"
chk "runner outbound rules" "$EGR" "tcp 443 443 1 None;tcp 5432 5432 0 $SG_DB;"

say "database security group: exactly one inbound rule, from the runner group"
chk "db inbound rules" "$(awsr ec2 describe-security-groups --group-ids "$SG_DB" --query 'SecurityGroups[0].IpPermissions[].[IpProtocol,FromPort,ToPort,length(IpRanges),length(Ipv6Ranges),UserIdGroupPairs[0].GroupId]' --output text | tr '\t' ' ')" "tcp 5432 5432 0 0 $SG_RUNNER"

say "private route table has only the local route (no internet gateway, no NAT)"
chk "private routes" "$(awsr ec2 describe-route-tables --route-table-ids "$RT_PRIV" --query 'RouteTables[0].Routes[].DestinationCidrBlock' --output text)" "10.77.0.0/16"
chk "private route table associations" "$(awsr ec2 describe-route-tables --route-table-ids "$RT_PRIV" --query 'RouteTables[0].Associations[].SubnetId' --output text | tr '\t' '\n' | sort | tr '\n' ' ')" "$(printf '%s\n' "$SUBNET_PRIV_A" "$SUBNET_PRIV_B" | sort | tr '\n' ' ')"
chk "NAT gateways in the VPC" "$(awsr ec2 describe-nat-gateways --filter "Name=vpc-id,Values=$VPC_ID" --query 'length(NatGateways[?State!=`deleted`])' --output text)" 0
chk "VPC endpoints in the VPC" "$(awsr ec2 describe-vpc-endpoints --filters "Name=vpc-id,Values=$VPC_ID" --query 'length(VpcEndpoints)' --output text)" 0

say "the runner's interface is the only one with a public address"
chk "interfaces with a public IPv4" "$(awsr ec2 describe-network-interfaces --filters "Name=vpc-id,Values=$VPC_ID" --query 'NetworkInterfaces[?Association.PublicIp!=`null`].NetworkInterfaceId' --output text)" "$ENI_ID"

say "database: private, encrypted, pinned, in the two private subnets"
chk "database properties" "$(awsr rds describe-db-instances --db-instance-identifier "$DB_ID" --query 'DBInstances[0].[PubliclyAccessible,StorageEncrypted,MultiAZ,BackupRetentionPeriod,EngineVersion,DBInstanceClass,StorageType,AllocatedStorage,DeletionProtection,DBSubnetGroup.VpcId]' --output text | tr '\t' ' ')" "False True False 0 $ENGINE_VERSION $DB_CLASS gp3 $DB_STORAGE_GIB False $VPC_ID"
chk "database subnets" "$(awsr rds describe-db-instances --db-instance-identifier "$DB_ID" --query 'DBInstances[0].DBSubnetGroup.Subnets[].SubnetIdentifier' --output text | tr '\t' '\n' | sort | tr '\n' ' ')" "$(printf '%s\n' "$SUBNET_PRIV_A" "$SUBNET_PRIV_B" | sort | tr '\n' ' ')"
chk "database security group" "$(awsr rds describe-db-instances --db-instance-identifier "$DB_ID" --query 'DBInstances[0].VpcSecurityGroups[].VpcSecurityGroupId' --output text)" "$SG_DB"
chk "rds.force_ssl in the parameter group" "$(awsr rds describe-db-parameters --db-parameter-group-name "$PGROUP" --query "Parameters[?ParameterName=='rds.force_ssl'].ParameterValue" --output text)" 1
echo "INFO certificate authority on the instance: $DB_CA_ID"

say "the database is not reachable from this machine (5 s connect attempt; a timeout or refusal is the pass)"
if timeout 5 bash -c "exec 3<>/dev/tcp/$DB_HOST/5432" 2>/dev/null; then echo "FAIL the database accepted a TCP connection from this machine"; FAILS=$((FAILS+1)); else echo "PASS no TCP connection from this machine"; fi

[ "$FAILS" -eq 0 ] && { say "network and privacy checks passed"; exit 0; }
die "$FAILS check(s) failed"
