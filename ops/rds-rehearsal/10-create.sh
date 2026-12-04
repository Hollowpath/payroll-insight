#!/usr/bin/env bash
# CREATES BILLABLE RESOURCES (about USD 0.30 for six hours; ceiling USD 2 before credits). Run only after the owner approved the spend.
# Every create call is followed at once by `rec`, which appends the returned ID to .local/rds-rehearsal/<run>/state.env.
# If this script stops anywhere, what exists is in state.env and is removed by: bash ops/rds-rehearsal/90-teardown.sh <run id>
# ORDER: network, bucket and staged artifacts (no password), IAM, runner, THEN ready_gate (Session Manager + harmless readiness command), and only
# then the DB subnet group, parameter group, RDS and the first database password upload. A runner that never gets ready stops the script before RDS.
. "$(dirname "$0")/lib.sh"
. "$HERE/ready-lib.sh"
need aws; need openssl; need gzip; need date

check_region_env
check_account                                   # account and region are verified before any write
bash "$HERE/00-preflight.sh"                    # read-only; refuses on leftovers, quota or orderability problems
[ -s "$IMG_DIR/migrate.tar.gz" ] && [ -s "$IMG_DIR/backend.tar.gz" ] || die "run 05-build-images.sh first"
RUN_ID="r$(date -u +%y%m%d%H%M)-$(openssl rand -hex 3)"
use_run "$RUN_ID"
umask 077
mkdir -p "$RUN_DIR"; : > "$STATE"; echo "$RUN_ID" > "$RUNS_DIR/LAST_RUN"
START_EPOCH="$(date -u +%s)"
# ABSOLUTE TEARDOWN DEADLINE: recorded (state.env and DEADLINE.txt) and shown BEFORE any create call. The runbook, every stage, the
# resource tags and the runner's fallback timers all use this one instant.
DEADLINE_EPOCH=$((START_EPOCH + HARD_LIMIT_SECONDS))
DEADLINE_UTC="$(date -u -d "@$DEADLINE_EPOCH" +%Y-%m-%dT%H:%M:%SZ)"
EXPIRES_BY="$DEADLINE_UTC"
rec ACCOUNT_ID "$ACCOUNT_ID"; rec START_EPOCH "$START_EPOCH"; rec DEADLINE_EPOCH "$DEADLINE_EPOCH"; rec DEADLINE_UTC "$DEADLINE_UTC"; rec EXPIRES_BY "$EXPIRES_BY"
rec RUNNER_TYPE_USED "$RUNNER_TYPE"
printf 'run %s
teardown deadline (UTC) %s
teardown deadline (local) %s
' "$RUN_ID" "$DEADLINE_UTC" "$(date -d "@$DEADLINE_EPOCH" '+%Y-%m-%d %H:%M:%S %z')" > "$RUN_DIR/DEADLINE.txt"
echo "################################################################################"
echo "# TEARDOWN DEADLINE: $DEADLINE_UTC   (local: $(date -d "@$DEADLINE_EPOCH" '+%Y-%m-%d %H:%M %z'))"
echo "# Run teardown before then: bash ops/rds-rehearsal/90-teardown.sh $RUN_ID"
echo "################################################################################"
confirm "This creates billable AWS resources in $REGION (estimate USD 0.30 for 6 h; ceiling USD $CEILING_USD before credits) and must be torn down by $DEADLINE_UTC."
trap 'rc=$?; [ $rc -eq 0 ] || echo "STOPPED (exit $rc). Teardown deadline ${DEADLINE_UTC:-n/a}. Partial creation is safe to remove: bash ops/rds-rehearsal/90-teardown.sh $RUN_ID   |   RDS only: see the standalone command in docs/rds-rehearsal-runbook.md (identifier $DB_ID)" >&2' EXIT
echo "RDS identifier will be: $DB_ID   (copy it now; it is also in $STATE)"

# ---- network ---------------------------------------------------------------------------------------------------------------------
say "VPC, internet gateway, subnets, route tables"
rec VPC_ID "$(awsr ec2 create-vpc --cidr-block 10.77.0.0/16 --tag-specifications "$(tag_spec vpc "$NAME-vpc")" --query Vpc.VpcId --output text)"
awsr ec2 wait vpc-available --vpc-ids "$VPC_ID"
awsr ec2 modify-vpc-attribute --vpc-id "$VPC_ID" --enable-dns-hostnames '{"Value":true}'
rec IGW_ID "$(awsr ec2 create-internet-gateway --tag-specifications "$(tag_spec internet-gateway "$NAME-igw")" --query InternetGateway.InternetGatewayId --output text)"
awsr ec2 attach-internet-gateway --internet-gateway-id "$IGW_ID" --vpc-id "$VPC_ID"; rec IGW_ATTACHED yes
rec SUBNET_PUB "$(awsr ec2 create-subnet --vpc-id "$VPC_ID" --cidr-block 10.77.0.0/24 --availability-zone "${REGION}a" --tag-specifications "$(tag_spec subnet "$NAME-public-a")" --query Subnet.SubnetId --output text)"
rec SUBNET_PRIV_A "$(awsr ec2 create-subnet --vpc-id "$VPC_ID" --cidr-block 10.77.10.0/24 --availability-zone "${REGION}a" --tag-specifications "$(tag_spec subnet "$NAME-private-a")" --query Subnet.SubnetId --output text)"
rec SUBNET_PRIV_B "$(awsr ec2 create-subnet --vpc-id "$VPC_ID" --cidr-block 10.77.11.0/24 --availability-zone "${REGION}b" --tag-specifications "$(tag_spec subnet "$NAME-private-b")" --query Subnet.SubnetId --output text)"
rec RT_PUB "$(awsr ec2 create-route-table --vpc-id "$VPC_ID" --tag-specifications "$(tag_spec route-table "$NAME-public")" --query RouteTable.RouteTableId --output text)"
awsr ec2 create-route --route-table-id "$RT_PUB" --destination-cidr-block 0.0.0.0/0 --gateway-id "$IGW_ID" >/dev/null
rec RTASSOC_PUB "$(awsr ec2 associate-route-table --route-table-id "$RT_PUB" --subnet-id "$SUBNET_PUB" --query AssociationId --output text)"
rec RT_PRIV "$(awsr ec2 create-route-table --vpc-id "$VPC_ID" --tag-specifications "$(tag_spec route-table "$NAME-private")" --query RouteTable.RouteTableId --output text)"
rec RTASSOC_PRIV_A "$(awsr ec2 associate-route-table --route-table-id "$RT_PRIV" --subnet-id "$SUBNET_PRIV_A" --query AssociationId --output text)"
rec RTASSOC_PRIV_B "$(awsr ec2 associate-route-table --route-table-id "$RT_PRIV" --subnet-id "$SUBNET_PRIV_B" --query AssociationId --output text)"

say "security groups (runner: no inbound at all; db: 5432 from the runner group only)"
rec SG_RUNNER "$(awsr ec2 create-security-group --group-name "$NAME-runner" --description "hrp rds rehearsal runner, no inbound" --vpc-id "$VPC_ID" --tag-specifications "$(tag_spec security-group "$NAME-runner")" --query GroupId --output text)"
rec SG_DB "$(awsr ec2 create-security-group --group-name "$NAME-db" --description "hrp rds rehearsal db, 5432 from runner only" --vpc-id "$VPC_ID" --tag-specifications "$(tag_spec security-group "$NAME-db")" --query GroupId --output text)"
awsr ec2 revoke-security-group-egress --group-id "$SG_RUNNER" --ip-permissions 'IpProtocol=-1,IpRanges=[{CidrIp=0.0.0.0/0}]' >/dev/null
awsr ec2 authorize-security-group-egress --group-id "$SG_RUNNER" --ip-permissions 'IpProtocol=tcp,FromPort=443,ToPort=443,IpRanges=[{CidrIp=0.0.0.0/0,Description=ssm-s3-packages}]' >/dev/null
awsr ec2 authorize-security-group-egress --group-id "$SG_RUNNER" --ip-permissions "IpProtocol=tcp,FromPort=5432,ToPort=5432,UserIdGroupPairs=[{GroupId=$SG_DB,Description=database}]" >/dev/null
awsr ec2 authorize-security-group-ingress --group-id "$SG_DB" --ip-permissions "IpProtocol=tcp,FromPort=5432,ToPort=5432,UserIdGroupPairs=[{GroupId=$SG_RUNNER,Description=runner}]" >/dev/null

# ---- bucket, uploads ---------------------------------------------------------------------------------------------------------------
say "S3 bucket (private) and uploads"
awsr s3api create-bucket --bucket "$BUCKET" --create-bucket-configuration "LocationConstraint=$REGION" >/dev/null; rec BUCKET_NAME "$BUCKET"
awsr s3api put-public-access-block --bucket "$BUCKET" --public-access-block-configuration BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true
awsr s3api put-bucket-tagging --bucket "$BUCKET" --tagging "TagSet=[{Key=Project,Value=$PROJECT},{Key=RunId,Value=$RUN_ID}]"
awsr s3 cp "$(lp "$IMG_DIR/migrate.tar.gz")" "s3://$BUCKET/images/migrate.tar.gz" --only-show-errors
awsr s3 cp "$(lp "$IMG_DIR/backend.tar.gz")" "s3://$BUCKET/images/backend.tar.gz" --only-show-errors
awsr s3 cp "$(lp "$HERE/runner-checks.sh")" "s3://$BUCKET/runner/runner-checks.sh" --only-show-errors
awsr s3 cp "$(lp "$HERE/probe-lib.sh")" "s3://$BUCKET/runner/probe-lib.sh" --only-show-errors

# ---- runner identity ---------------------------------------------------------------------------------------------------------------
say "IAM role and instance profile for the runner"
cat > "$RUN_DIR/trust.json" <<'EOF'
{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"ec2.amazonaws.com"},"Action":"sts:AssumeRole"}]}
EOF
cat > "$RUN_DIR/inline.json" <<EOF
{"Version":"2012-10-17","Statement":[
 {"Effect":"Allow","Action":["s3:GetObject"],"Resource":"arn:aws:s3:::$BUCKET/*"},
 {"Effect":"Allow","Action":["s3:PutObject"],"Resource":"arn:aws:s3:::$BUCKET/reports/*"},
 {"Effect":"Allow","Action":["s3:ListBucket"],"Resource":"arn:aws:s3:::$BUCKET"},
 {"Effect":"Allow","Action":["rds:DeleteDBInstance","rds:DescribeDBInstances","rds:DescribeDBLogFiles","rds:DownloadDBLogFilePortion"],"Resource":"$DB_ARN_EXPECTED"}]}
EOF
awsr iam create-role --role-name "$ROLE_NAME" --assume-role-policy-document "$(fileurl "$RUN_DIR/trust.json")" --tags "Key=Project,Value=$PROJECT" "Key=RunId,Value=$RUN_ID" >/dev/null
rec ROLE_CREATED "$ROLE_NAME"
awsr iam attach-role-policy --role-name "$ROLE_NAME" --policy-arn arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore; rec ROLE_SSM_ATTACHED yes
awsr iam put-role-policy --role-name "$ROLE_NAME" --policy-name "$NAME-inline" --policy-document "$(fileurl "$RUN_DIR/inline.json")"; rec ROLE_INLINE_PUT "$NAME-inline"
awsr iam create-instance-profile --instance-profile-name "$PROFILE_NAME" --tags "Key=Project,Value=$PROJECT" "Key=RunId,Value=$RUN_ID" >/dev/null
rec PROFILE_CREATED "$PROFILE_NAME"
awsr iam add-role-to-instance-profile --instance-profile-name "$PROFILE_NAME" --role-name "$ROLE_NAME"; rec PROFILE_HAS_ROLE yes
awsr iam wait instance-profile-exists --instance-profile-name "$PROFILE_NAME"

# ---- runner ------------------------------------------------------------------------------------------------------------------------
say "runner ($RUNNER_TYPE, public IPv4 for outbound only, no inbound rule, no key pair, IMDSv2)"
cat > "$RUN_DIR/userdata.sh" <<EOF
#!/bin/bash
set -u
exec >>/var/log/hrp-userdata.log 2>&1
cat >/usr/local/bin/hrp-deadman.sh <<'EOS'
#!/bin/bash
aws rds delete-db-instance --region $REGION --db-instance-identifier $DB_ID --skip-final-snapshot --delete-automated-backups
EOS
chmod 700 /usr/local/bin/hrp-deadman.sh
# Fallback timers are computed from the ABSOLUTE deadline ($DEADLINE_UTC), not from boot time: delete the database at the deadline,
# power off (the instance terminates) 15 minutes later. If the deadline has already passed they fire within 1 to 2 minutes.
now=\$(date +%s)
db_in=\$(( $DEADLINE_EPOCH - now )); [ "\$db_in" -lt 60 ] && db_in=60
off_in=\$(( $DEADLINE_EPOCH + 900 - now )); [ "\$off_in" -lt 120 ] && off_in=120
systemd-run --on-active="\${db_in}s" --unit=hrp-deadman /usr/local/bin/hrp-deadman.sh
systemd-run --on-active="\${off_in}s" --unit=hrp-terminate /usr/sbin/shutdown -h now
dnf -y install docker
systemctl enable --now docker
EOF
rec AMI_ID "$(awsr ssm get-parameter --name /aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64 --query Parameter.Value --output text)"
INSTANCE=""
for i in $(seq 1 12); do
  if INSTANCE="$(awsr ec2 run-instances --image-id "$AMI_ID" --instance-type "$RUNNER_TYPE" --count 1 \
      --network-interfaces "DeviceIndex=0,SubnetId=$SUBNET_PUB,Groups=$SG_RUNNER,AssociatePublicIpAddress=true,DeleteOnTermination=true" \
      --block-device-mappings 'DeviceName=/dev/xvda,Ebs={VolumeSize=8,VolumeType=gp3,DeleteOnTermination=true,Encrypted=true}' \
      --iam-instance-profile "Name=$PROFILE_NAME" --metadata-options HttpTokens=required,HttpEndpoint=enabled \
      --instance-initiated-shutdown-behavior terminate --user-data "$(fileurl "$RUN_DIR/userdata.sh")" \
      --tag-specifications "$(tag_spec instance "$NAME-runner")" "$(tag_spec volume "$NAME-runner")" \
      --query 'Instances[0].InstanceId' --output text 2>"$RUN_DIR/run-instances.err")"; then break; fi
  grep -q 'Invalid IAM Instance Profile' "$RUN_DIR/run-instances.err" || { cat "$RUN_DIR/run-instances.err" >&2; die "run-instances failed"; }
  echo "   instance profile not visible yet; retry $i/12"; sleep 10
done
[ -n "$INSTANCE" ] || die "run-instances never succeeded"
rec INSTANCE_ID "$INSTANCE"
awsr ec2 wait instance-running --instance-ids "$INSTANCE_ID"
read -r VOL ENI <<<"$(awsr ec2 describe-instances --instance-ids "$INSTANCE_ID" --query 'Reservations[0].Instances[0].[BlockDeviceMappings[0].Ebs.VolumeId,NetworkInterfaces[0].NetworkInterfaceId]' --output text)"
rec VOLUME_ID "$VOL"; rec ENI_ID "$ENI"

ready_gate

# ---- the database: created ONLY after the runner passed its readiness command -------------------------------------------------
say "DB subnet group and parameter group (logging starts at none/panic for step 0 only; 20-checks.sh sets ddl/error afterwards)"
awsr rds create-db-subnet-group --db-subnet-group-name "$DBSUBNETGRP" --db-subnet-group-description "hrp rds rehearsal private subnets" \
  --subnet-ids "$SUBNET_PRIV_A" "$SUBNET_PRIV_B" --tags "Key=Project,Value=$PROJECT" "Key=RunId,Value=$RUN_ID" >/dev/null
rec DBSUBNETGRP_NAME "$DBSUBNETGRP"
awsr rds create-db-parameter-group --db-parameter-group-name "$PGROUP" --db-parameter-group-family postgres16 \
  --description "hrp rds rehearsal parameters" --tags "Key=Project,Value=$PROJECT" "Key=RunId,Value=$RUN_ID" >/dev/null
rec PGROUP_NAME "$PGROUP"
awsr rds modify-db-parameter-group --db-parameter-group-name "$PGROUP" --parameters \
  "ParameterName=rds.force_ssl,ParameterValue=1,ApplyMethod=immediate" \
  "ParameterName=log_statement,ParameterValue=none,ApplyMethod=immediate" \
  "ParameterName=log_min_error_statement,ParameterValue=panic,ApplyMethod=immediate" \
  "ParameterName=log_min_duration_statement,ParameterValue=-1,ApplyMethod=immediate" \
  "ParameterName=pg_stat_statements.track_utility,ParameterValue=0,ApplyMethod=immediate" >/dev/null

say "master password (local file, never on a command line; passed with file://)"
printf '%s' "$(openssl rand -hex 24)" > "$RUN_DIR/master.pw"
say "RDS instance (PostgreSQL $ENGINE_VERSION, $DB_CLASS, ${DB_STORAGE_GIB} GiB gp3, private, no backups, no Multi-AZ)"
read -r DBI_RES DBI_ARN <<<"$(awsr rds create-db-instance \
  --db-instance-identifier "$DB_ID" --engine postgres --engine-version "$ENGINE_VERSION" \
  --db-instance-class "$DB_CLASS" --storage-type gp3 --allocated-storage "$DB_STORAGE_GIB" --storage-encrypted \
  --master-username rehearsal_master --master-user-password "$(fileurl "$RUN_DIR/master.pw")" \
  --db-subnet-group-name "$DBSUBNETGRP" --vpc-security-group-ids "$SG_DB" --db-parameter-group-name "$PGROUP" \
  --no-publicly-accessible --backup-retention-period 0 --no-multi-az --no-auto-minor-version-upgrade --no-deletion-protection \
  --monitoring-interval 0 --no-enable-performance-insights --no-enable-iam-database-authentication --port 5432 \
  --tags "Key=Project,Value=$PROJECT" "Key=RunId,Value=$RUN_ID" "Key=ExpiresBy,Value=$EXPIRES_BY" "Key=Name,Value=$NAME" \
  --query 'DBInstance.[DbiResourceId,DBInstanceArn]' --output text)"
rec DBI_RESOURCE_ID "$DBI_RES"; rec DB_ARN "$DBI_ARN"
[ "$DBI_ARN" = "$DB_ARN_EXPECTED" ] || die "the database ARN differs from the one in the runner policy (expected $DB_ARN_EXPECTED); run 90-teardown.sh"
awsr s3 cp "$(lp "$RUN_DIR/master.pw")" "s3://$BUCKET/secrets/master.pw" --only-show-errors   # the FIRST upload of any database password; removed by 20-checks.sh once the runner has read it
echo "   >>> RDS is being created: $DB_ID (resource id $DBI_RESOURCE_ID). Standalone delete: see the top of docs/rds-rehearsal-runbook.md"


# ---- wait for the database -----------------------------------------------------------------------------------------------------------
say "waiting for the database to become available (usually 5 to 15 min)"
awsr rds wait db-instance-available --db-instance-identifier "$DB_ID"
read -r DBHOST CAID ENGV CLS STG GIB PUB ENC MAZ BKP DEL <<<"$(awsr rds describe-db-instances --db-instance-identifier "$DB_ID" \
  --query 'DBInstances[0].[Endpoint.Address,CACertificateIdentifier,EngineVersion,DBInstanceClass,StorageType,AllocatedStorage,PubliclyAccessible,StorageEncrypted,MultiAZ,BackupRetentionPeriod,DeletionProtection]' --output text)"
rec DB_HOST "$DBHOST"; rec DB_CA_ID "$CAID"
[ "$ENGV" = "$ENGINE_VERSION" ] && [ "$CLS" = "$DB_CLASS" ] && [ "$STG" = gp3 ] && [ "$GIB" = "$DB_STORAGE_GIB" ] && [ "$PUB" = False ] \
  && [ "$ENC" = True ] && [ "$MAZ" = False ] && [ "$BKP" = 0 ] && [ "$DEL" = False ] || die "the created instance does not match the pins: $ENGV $CLS $STG $GIB public=$PUB enc=$ENC multi=$MAZ backup=$BKP del=$DEL"
cat > "$RUN_DIR/run.env" <<EOF
REGION=$REGION
DB_ID=$DB_ID
DB_HOST=$DB_HOST
BUCKET=$BUCKET
ENGINE_VERSION=$ENGINE_VERSION
EOF
awsr s3 cp "$(lp "$RUN_DIR/run.env")" "s3://$BUCKET/runner/run.env" --only-show-errors

say "created and pinned settings confirmed (engine $ENGV, CA $DB_CA_ID). Elapsed: $(( ($(date -u +%s) - START_EPOCH) / 60 )) min"
echo "NEXT: bash ops/rds-rehearsal/30-verify-network.sh $RUN_ID ; then bash ops/rds-rehearsal/20-checks.sh $RUN_ID all"
echo "TEARDOWN (do not forget; the absolute deadline is $DEADLINE_UTC): bash ops/rds-rehearsal/90-teardown.sh $RUN_ID"
