#!/usr/bin/env bash
# CREATES BILLABLE RESOURCES. Run only after the owner approved the spend (docs/hosted-demo-launch-plan.md; PROPOSED: 24-hour lifetime, USD 3 ceiling
# before credits). Every create call is followed at once by `rec`, which appends the returned ID to .local/hosted-demo/<run>/state.env. If this script
# stops anywhere, what exists is in state.env and is removed by: bash ops/hosted-demo/90-teardown.sh <run id>
#
# EXPLICIT INPUTS (all required, none has a default; see lib.sh check_inputs):
#   EXPECTED_ACCOUNT_ID  DEMO_HOST  ALLOWED_HTTPS_CIDR  DEMO_DEADLINE_UTC  CERT_METHOD (+ CERT_DIR | ACME_EMAIL, CERTBOT_IMAGE, ALLOW_PORT80_WINDOW)
#   COMPOSE_VERSION  COMPOSE_SHA256
# OPTIONAL, off by default: EMPLOYEE_INVITATIONS=yes [INVITATION_VALIDITY_DAYS=1..7] (an email-sign-in pool and the app's account lifecycle: invitations, suspension, reset, verified login-email change; docs/hosted-demo-runbook.md section 24)
#   which REQUIRES ADMIN_EMAIL=<a real inbox you control> (real-email Administrator bootstrap, section 24; the address is not stored in state, run.env or any log)
# ORDER (the rehearsal's, after its third run): network and groups, bucket and staged artifacts (no password), IAM, host + data volume + Elastic IP, THEN
# ready_gate (Session Manager + a harmless readiness command: Docker, Compose, staged artifacts), and ONLY THEN the DB subnet group, parameter group, RDS
# and the first database password upload. A host that never gets ready stops the script before RDS and before any password exists.
. "$(dirname "$0")/lib.sh"
. "$REH/ready-lib.sh"
. "$HERE/cert-lib.sh"
need aws; need openssl; need gzip; need date; need awk

check_region_env
check_inputs                                    # hostname, CIDR, deadline, certificate method, Compose pin: validated before any AWS call
[[ "$COMPOSE_VERSION" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "COMPOSE_VERSION must look like v2.40.3"
for i in "${IMAGES[@]}"; do [ -s "$IMG_DIR/$i.tar.gz" ] || die "run ops/hosted-demo/05-build-images.sh first ($i.tar.gz is missing)"; done
if [ "$CERT_METHOD" = local-ca ]; then     # the demo CA: public certificate and leaf checked here; the CA key is not an input and may not be in CERT_DIR
  out="$(local_ca_check "$LOCAL_CA_CERT" "$CERT_DIR" "$DEMO_HOST" "$DEMO_DEADLINE_EPOCH")" || die "the local-ca certificate is not usable: $out"; say "$out"
  out="$(cert_check "$CERT_DIR/fullchain.pem" "$CERT_DIR/privkey.pem" "$DEMO_HOST" "$DEMO_DEADLINE_EPOCH")" || die "CERT_DIR does not hold a usable certificate: $out"; say "$out"
fi
if [ "$CERT_METHOD" = dns01-file ]; then   # a certificate that cannot serve the demo is found now, not after RDS exists
  out="$(cert_check "$CERT_DIR/fullchain.pem" "$CERT_DIR/privkey.pem" "$DEMO_HOST" "$DEMO_DEADLINE_EPOCH")" || die "CERT_DIR does not hold a usable certificate: $out"
  say "$out"
fi
check_account
bash "$REH/00-preflight.sh"                     # read-only; refuses on leftovers, quota or orderability problems
[ -z "$(awsr rds describe-db-instances --query "DBInstances[?starts_with(DBInstanceIdentifier,'$PROJECT-')].DBInstanceIdentifier" --output text 2>/dev/null | tr -d '\r\t ')" ] || die "a $PROJECT-* database already exists; tear that run down first"
RUN_ID="d$(date -u +%y%m%d%H%M)-$(openssl rand -hex 3)"
use_run "$RUN_ID"
DB_ARN_EXPECTED="arn:aws:rds:$REGION:$ACCOUNT_ID:db:$DB_ID"
umask 077
mkdir -p "$RUN_DIR"; : > "$STATE"; echo "$RUN_ID" > "$RUNS_DIR/LAST_RUN"
START_EPOCH="$(date -u +%s)"
# ABSOLUTE TEARDOWN DEADLINE: the owner's input, recorded (state.env and DEADLINE.txt) and shown BEFORE any create call; the tags and the host's
# power-off timer use this one instant.
DEADLINE_EPOCH="$DEMO_DEADLINE_EPOCH"; DEADLINE_UTC="$DEMO_DEADLINE_UTC"; EXPIRES_BY="$DEADLINE_UTC"
rec ACCOUNT_ID "$ACCOUNT_ID"; rec START_EPOCH "$START_EPOCH"; rec DEADLINE_EPOCH "$DEADLINE_EPOCH"; rec DEADLINE_UTC "$DEADLINE_UTC"; rec EXPIRES_BY "$EXPIRES_BY"
if [ "${REHEARSAL:-}" = yes ]; then rec REHEARSAL_USED yes; rec REHEARSAL_RUN_ID "$RUN_ID"; fi   # the host's provision stage writes the database marker from these
rec DEMO_HOST_NAME "$DEMO_HOST"; rec HTTPS_CIDR "$ALLOWED_HTTPS_CIDR"; rec CERT_METHOD_USED "$CERT_METHOD"; rec URL_ORIGIN "https://$DEMO_HOST"; rec HOST_TYPE_USED "$HOST_TYPE"
printf 'run %s\nteardown deadline (UTC) %s\nteardown deadline (local) %s\nhost name %s\nHTTPS allowed from %s\n' "$RUN_ID" "$DEADLINE_UTC" "$(date -d "@$DEADLINE_EPOCH" '+%Y-%m-%d %H:%M:%S %z')" "$DEMO_HOST" "$ALLOWED_HTTPS_CIDR" > "$RUN_DIR/DEADLINE.txt"
echo "################################################################################"
echo "# TEARDOWN DEADLINE: $DEADLINE_UTC   (local: $(date -d "@$DEADLINE_EPOCH" '+%Y-%m-%d %H:%M %z'))   lifetime $LIFETIME_HOURS h"
echo "# Estimate for that lifetime: USD $EST_USD before credits (ceiling USD $CEILING_USD). Forgotten: about USD $(estimate_usd 24) per day."
echo "# HTTPS (443) open to: $ALLOWED_HTTPS_CIDR     host name: $DEMO_HOST     certificate: $CERT_METHOD"
echo "# Run teardown before then: bash ops/hosted-demo/90-teardown.sh $RUN_ID"
echo "################################################################################"
confirm "This creates billable AWS resources in $REGION and must be torn down by $DEADLINE_UTC."
trap 'rc=$?; [ $rc -eq 0 ] || echo "STOPPED (exit $rc). Teardown deadline ${DEADLINE_UTC:-n/a}. Partial creation is safe to remove: bash ops/hosted-demo/90-teardown.sh $RUN_ID   |   RDS only: identifier $DB_ID (aws rds delete-db-instance --skip-final-snapshot)" >&2' EXIT
echo "RDS identifier will be: $DB_ID   (copy it now; it is also in $STATE)"

# ---- network ---------------------------------------------------------------------------------------------------------------------
say "VPC, internet gateway, subnets, route tables"
rec VPC_ID "$(awsr ec2 create-vpc --cidr-block 10.78.0.0/16 --tag-specifications "$(tag_spec vpc "$NAME-vpc")" --query Vpc.VpcId --output text)"
awsr ec2 wait vpc-available --vpc-ids "$VPC_ID"
awsr ec2 modify-vpc-attribute --vpc-id "$VPC_ID" --enable-dns-hostnames '{"Value":true}'
rec IGW_ID "$(awsr ec2 create-internet-gateway --tag-specifications "$(tag_spec internet-gateway "$NAME-igw")" --query InternetGateway.InternetGatewayId --output text)"
awsr ec2 attach-internet-gateway --internet-gateway-id "$IGW_ID" --vpc-id "$VPC_ID"; rec IGW_ATTACHED yes
rec SUBNET_PUB "$(awsr ec2 create-subnet --vpc-id "$VPC_ID" --cidr-block 10.78.0.0/24 --availability-zone "${REGION}a" --tag-specifications "$(tag_spec subnet "$NAME-public-a")" --query Subnet.SubnetId --output text)"
rec SUBNET_PRIV_A "$(awsr ec2 create-subnet --vpc-id "$VPC_ID" --cidr-block 10.78.10.0/24 --availability-zone "${REGION}a" --tag-specifications "$(tag_spec subnet "$NAME-private-a")" --query Subnet.SubnetId --output text)"
rec SUBNET_PRIV_B "$(awsr ec2 create-subnet --vpc-id "$VPC_ID" --cidr-block 10.78.11.0/24 --availability-zone "${REGION}b" --tag-specifications "$(tag_spec subnet "$NAME-private-b")" --query Subnet.SubnetId --output text)"
rec RT_PUB "$(awsr ec2 create-route-table --vpc-id "$VPC_ID" --tag-specifications "$(tag_spec route-table "$NAME-public")" --query RouteTable.RouteTableId --output text)"
awsr ec2 create-route --route-table-id "$RT_PUB" --destination-cidr-block 0.0.0.0/0 --gateway-id "$IGW_ID" >/dev/null
rec RTASSOC_PUB "$(awsr ec2 associate-route-table --route-table-id "$RT_PUB" --subnet-id "$SUBNET_PUB" --query AssociationId --output text)"
rec RT_PRIV "$(awsr ec2 create-route-table --vpc-id "$VPC_ID" --tag-specifications "$(tag_spec route-table "$NAME-private")" --query RouteTable.RouteTableId --output text)"
rec RTASSOC_PRIV_A "$(awsr ec2 associate-route-table --route-table-id "$RT_PRIV" --subnet-id "$SUBNET_PRIV_A" --query AssociationId --output text)"
rec RTASSOC_PRIV_B "$(awsr ec2 associate-route-table --route-table-id "$RT_PRIV" --subnet-id "$SUBNET_PRIV_B" --query AssociationId --output text)"

say "security groups (host: HTTPS only from $ALLOWED_HTTPS_CIDR, no SSH, no port 80; db: 5432 from the host group only)"
rec SG_RUNNER "$(awsr ec2 create-security-group --group-name "$NAME-host" --description "hrp demo host: 443 from the allowed CIDR only" --vpc-id "$VPC_ID" --tag-specifications "$(tag_spec security-group "$NAME-host")" --query GroupId --output text)"
rec SG_DB "$(awsr ec2 create-security-group --group-name "$NAME-db" --description "hrp demo db, 5432 from the host only" --vpc-id "$VPC_ID" --tag-specifications "$(tag_spec security-group "$NAME-db")" --query GroupId --output text)"
awsr ec2 revoke-security-group-egress --group-id "$SG_RUNNER" --ip-permissions 'IpProtocol=-1,IpRanges=[{CidrIp=0.0.0.0/0}]' >/dev/null
awsr ec2 authorize-security-group-egress --group-id "$SG_RUNNER" --ip-permissions 'IpProtocol=tcp,FromPort=443,ToPort=443,IpRanges=[{CidrIp=0.0.0.0/0,Description=cognito-acme-registry-s3-ssm}]' >/dev/null
awsr ec2 authorize-security-group-egress --group-id "$SG_RUNNER" --ip-permissions "IpProtocol=tcp,FromPort=5432,ToPort=5432,UserIdGroupPairs=[{GroupId=$SG_DB,Description=database}]" >/dev/null
awsr ec2 authorize-security-group-ingress --group-id "$SG_RUNNER" --ip-permissions "IpProtocol=tcp,FromPort=443,ToPort=443,IpRanges=[{CidrIp=$ALLOWED_HTTPS_CIDR,Description=demo-https-viewers}]" >/dev/null
rec HTTPS_RULE_OPEN yes
awsr ec2 authorize-security-group-ingress --group-id "$SG_DB" --ip-permissions "IpProtocol=tcp,FromPort=5432,ToPort=5432,UserIdGroupPairs=[{GroupId=$SG_RUNNER,Description=host}]" >/dev/null

# ---- bucket, uploads ---------------------------------------------------------------------------------------------------------------
say "S3 bucket (private) and uploads (no password, no certificate key)"
awsr s3api create-bucket --bucket "$BUCKET" --create-bucket-configuration "LocationConstraint=$REGION" >/dev/null; rec BUCKET_NAME "$BUCKET"
awsr s3api put-public-access-block --bucket "$BUCKET" --public-access-block-configuration BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true
awsr s3api put-bucket-tagging --bucket "$BUCKET" --tagging "TagSet=[{Key=Project,Value=$PROJECT},{Key=RunId,Value=$RUN_ID}]"
for i in "${IMAGES[@]}"; do awsr s3 cp "$(lp "$IMG_DIR/$i.tar.gz")" "s3://$BUCKET/images/$i.tar.gz" --only-show-errors; done
awsr s3 cp "$(lp "$HERE/host-stages.sh")" "s3://$BUCKET/host/host-stages.sh" --only-show-errors
awsr s3 cp "$(lp "$REH/probe-lib.sh")" "s3://$BUCKET/host/probe-lib.sh" --only-show-errors
awsr s3 cp "$(lp "$HERE/cert-lib.sh")" "s3://$BUCKET/host/cert-lib.sh" --only-show-errors
awsr s3 cp "$(lp "$HERE/payslip-lib.sh")" "s3://$BUCKET/host/payslip-lib.sh" --only-show-errors
awsr s3 cp "$(lp "$ROOT_DIR/docker-compose.hosted.yml")" "s3://$BUCKET/deploy/docker-compose.hosted.yml" --only-show-errors
awsr s3 cp "$(lp "$ROOT_DIR/docker-compose.hosted-demo.yml")" "s3://$BUCKET/deploy/docker-compose.hosted-demo.yml" --only-show-errors
awsr s3 cp "$(lp "$ROOT_DIR/hosted/proxy.conf")" "s3://$BUCKET/deploy/proxy.conf" --only-show-errors

write_run_env() { # names and ids only; uploaded twice (early for the certificate stages, complete once the database exists)
  { echo "REGION=$REGION"; echo "DB_ID=$DB_ID"; echo "BUCKET=$BUCKET"; echo "ENGINE_VERSION=$ENGINE_VERSION"; echo "DEMO_HOST=$DEMO_HOST"
    echo "DATA_VOLUME_ID=${DATA_VOLUME_ID:-}"; echo "DEADLINE_EPOCH=$DEADLINE_EPOCH"; [ -z "${DB_HOST:-}" ] || echo "DB_HOST=$DB_HOST"
    echo "DOCUMENTS_WORKER=${DOCUMENTS_WORKER_USED:-no}"; echo "EXPLANATIONS=${EXPLANATIONS_USED:-no}"
    [ "${EXPLANATIONS_USED:-no}" != bedrock-mantle ] || { echo "BEDROCK_REGION=$BEDROCK_REGION"; echo "BEDROCK_MODEL_ID=$BEDROCK_MODEL_ID"; }
    if [ "${REVIEW_PLANNER_USED:-no}" = yes ]; then echo "HRPAYROLL_REVIEW_PLANNER_ENABLED=true"; else echo "HRPAYROLL_REVIEW_PLANNER_ENABLED=false"; fi
    echo "INVITATIONS=${INVITATIONS_USED:-no}"; [ "${INVITATIONS_USED:-no}" != yes ] || echo "INVITATION_VALIDITY_DAYS=$INVITATION_VALIDITY_DAYS_USED"
    echo "REHEARSAL=${REHEARSAL_USED:-no}"; [ "${REHEARSAL_USED:-no}" != yes ] || echo "REHEARSAL_RUN_ID=$REHEARSAL_RUN_ID"; } > "$RUN_DIR/run.env"
  awsr s3 cp "$(lp "$RUN_DIR/run.env")" "s3://$BUCKET/runner/run.env" --only-show-errors
}

# ---- host identity: no RDS or EC2 rights; Cognito rights only by the opt-in grant in 20-cognito.sh (never in this policy) --------------------------------------------------------------------------------------
say "IAM role and instance profile for the host (SSM, read the bucket, write reports/)"
cat > "$RUN_DIR/trust.json" <<'EOF'
{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"ec2.amazonaws.com"},"Action":"sts:AssumeRole"}]}
EOF
# Optional Bedrock Mantle explanations: one more statement, ONLY when EXPLANATIONS=bedrock-mantle (docs/hosted-demo-runbook.md, section 21). CreateInference on the region's projects,
# as in AWS's AmazonBedrockMantleInferenceAccess managed policy; no queue, no other Bedrock action, no bearer-token action.
MANTLE_STMT=""; IMDS_HOPS=""
if [ "${EXPLANATIONS:-}" = bedrock-mantle ]; then
  MANTLE_STMT=",
 {\"Effect\":\"Allow\",\"Action\":[\"bedrock-mantle:CreateInference\"],\"Resource\":\"arn:aws:bedrock-mantle:$BEDROCK_REGION:$ACCOUNT_ID:project/*\"}"
  IMDS_HOPS=",HttpPutResponseHopLimit=2"     # the backend runs in a container: with IMDSv2 required, one hop would not reach the instance role (AWS EC2 guide)
  rec EXPLANATIONS_USED bedrock-mantle; rec BEDROCK_REGION "$BEDROCK_REGION"; rec BEDROCK_MODEL_ID "$BEDROCK_MODEL_ID"
fi
[ "${HRPAYROLL_REVIEW_PLANNER_ENABLED:-}" != true ] || rec REVIEW_PLANNER_USED yes     # no IAM statement of its own: it uses the one above
[ "${DOCUMENTS_WORKER:-}" != yes ] || rec DOCUMENTS_WORKER_USED yes
# OPT-IN employee invitations (runbook section 24): the backend container calls Cognito with the instance role, so IMDSv2 stays required and the hop limit is 2 (one hop would not
# reach the role from a container). The Cognito actions are NOT in the inline policy above: they are granted by 20-cognito.sh on the pool's exact ARN once it exists.
if [ "${EMPLOYEE_INVITATIONS:-}" = yes ]; then IMDS_HOPS=",HttpPutResponseHopLimit=2"; rec INVITATIONS_USED yes; rec INVITATION_VALIDITY_DAYS_USED "$INVITATION_DAYS"; fi
# The real-email Administrator choice is recorded as a flag only (never the address): 20-cognito.sh needs the address given again and refuses a mismatch with this flag.
[ "${EMPLOYEE_INVITATIONS:-}" != yes ] || rec ADMIN_EMAIL_REAL_USED yes
cat > "$RUN_DIR/inline.json" <<EOF
{"Version":"2012-10-17","Statement":[
 {"Effect":"Allow","Action":["s3:GetObject"],"Resource":"arn:aws:s3:::$BUCKET/*"},
 {"Effect":"Allow","Action":["s3:PutObject"],"Resource":"arn:aws:s3:::$BUCKET/reports/*"},
 {"Effect":"Allow","Action":["s3:ListBucket"],"Resource":"arn:aws:s3:::$BUCKET"}$MANTLE_STMT]}
EOF
awsr iam create-role --role-name "$ROLE_NAME" --assume-role-policy-document "$(fileurl "$RUN_DIR/trust.json")" --tags "Key=Project,Value=$PROJECT" "Key=RunId,Value=$RUN_ID" >/dev/null
rec ROLE_CREATED "$ROLE_NAME"
awsr iam attach-role-policy --role-name "$ROLE_NAME" --policy-arn arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore; rec ROLE_SSM_ATTACHED yes
awsr iam put-role-policy --role-name "$ROLE_NAME" --policy-name "$NAME-inline" --policy-document "$(fileurl "$RUN_DIR/inline.json")"; rec ROLE_INLINE_PUT "$NAME-inline"
awsr iam create-instance-profile --instance-profile-name "$PROFILE_NAME" --tags "Key=Project,Value=$PROJECT" "Key=RunId,Value=$RUN_ID" >/dev/null
rec PROFILE_CREATED "$PROFILE_NAME"
awsr iam add-role-to-instance-profile --instance-profile-name "$PROFILE_NAME" --role-name "$ROLE_NAME"; rec PROFILE_HAS_ROLE yes
awsr iam wait instance-profile-exists --instance-profile-name "$PROFILE_NAME"

# ---- host, data volume, Elastic IP -----------------------------------------------------------------------------------------------------
say "payslip data volume (5 GiB gp3, encrypted, survives host termination until teardown)"
rec DATA_VOLUME_ID "$(awsr ec2 create-volume --availability-zone "${REGION}a" --size 5 --volume-type gp3 --encrypted --tag-specifications "$(tag_spec volume "$NAME-documents")" --query VolumeId --output text)"
awsr ec2 wait volume-available --volume-ids "$DATA_VOLUME_ID"

say "host ($HOST_TYPE; HTTPS only; no key pair; IMDSv2); it powers off and terminates 15 minutes after the absolute deadline"
cat > "$RUN_DIR/userdata.sh" <<EOF
#!/bin/bash
set -u
exec >>/var/log/hrp-userdata.log 2>&1
# Fallback: terminate the HOST 15 minutes after the absolute deadline ($DEADLINE_UTC), computed from the deadline, not from boot time. It never
# touches RDS or the data volume; teardown does that.
now=\$(date +%s)
off_in=\$(( $DEADLINE_EPOCH + 900 - now )); [ "\$off_in" -lt 120 ] && off_in=120
systemd-run --on-active="\${off_in}s" --unit=hrp-terminate /usr/sbin/shutdown -h now
dnf -y install docker xfsprogs
systemctl enable --now docker
# Docker Compose plugin: the reviewed release, verified against the owner's SHA-256 before it is installed (anything else is refused).
mkdir -p /usr/local/lib/docker/cli-plugins
curl -fsSL -o /tmp/docker-compose "https://github.com/docker/compose/releases/download/$COMPOSE_VERSION/docker-compose-linux-x86_64"
if echo "$COMPOSE_SHA256  /tmp/docker-compose" | sha256sum -c - >/dev/null 2>&1; then install -m 755 /tmp/docker-compose /usr/local/lib/docker/cli-plugins/docker-compose; else echo "compose checksum mismatch: not installed"; fi
rm -f /tmp/docker-compose
EOF
rec AMI_ID "$(awsr ssm get-parameter --name /aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64 --query Parameter.Value --output text)"
INSTANCE=""
for i in $(seq 1 12); do
  if INSTANCE="$(awsr ec2 run-instances --image-id "$AMI_ID" --instance-type "$HOST_TYPE" --count 1 \
      --network-interfaces "DeviceIndex=0,SubnetId=$SUBNET_PUB,Groups=$SG_RUNNER,AssociatePublicIpAddress=true,DeleteOnTermination=true" \
      --block-device-mappings 'DeviceName=/dev/xvda,Ebs={VolumeSize=10,VolumeType=gp3,DeleteOnTermination=true,Encrypted=true}' \
      --iam-instance-profile "Name=$PROFILE_NAME" --metadata-options "HttpTokens=required,HttpEndpoint=enabled$IMDS_HOPS" \
      --instance-initiated-shutdown-behavior terminate --user-data "$(fileurl "$RUN_DIR/userdata.sh")" \
      --tag-specifications "$(tag_spec instance "$NAME-host")" "$(tag_spec volume "$NAME-host")" \
      --query 'Instances[0].InstanceId' --output text 2>"$RUN_DIR/run-instances.err")"; then break; fi
  grep -q 'Invalid IAM Instance Profile' "$RUN_DIR/run-instances.err" || { cat "$RUN_DIR/run-instances.err" >&2; die "run-instances failed"; }
  echo "   instance profile not visible yet; retry $i/12"; sleep 10
done
[ -n "$INSTANCE" ] || die "run-instances never succeeded"
rec INSTANCE_ID "$INSTANCE"
awsr ec2 wait instance-running --instance-ids "$INSTANCE_ID"
read -r VOL ENI <<<"$(awsr ec2 describe-instances --instance-ids "$INSTANCE_ID" --query 'Reservations[0].Instances[0].[BlockDeviceMappings[0].Ebs.VolumeId,NetworkInterfaces[0].NetworkInterfaceId]' --output text)"
rec VOLUME_ID "$VOL"; rec ENI_ID "$ENI"
awsr ec2 attach-volume --volume-id "$DATA_VOLUME_ID" --instance-id "$INSTANCE_ID" --device /dev/sdf >/dev/null; rec DATA_VOLUME_ATTACHED yes
read -r EIP_A EIP_IP <<<"$(awsr ec2 allocate-address --domain vpc --tag-specifications "$(tag_spec elastic-ip "$NAME-eip")" --query '[AllocationId,PublicIp]' --output text)"
rec EIP_ALLOC "$EIP_A"; rec ELASTIC_IP "$EIP_IP"
rec EIP_ASSOC "$(awsr ec2 associate-address --instance-id "$INSTANCE_ID" --allocation-id "$EIP_ALLOC" --query AssociationId --output text)"
echo "################################################################################"
if [ "$CERT_METHOD" = local-ca ]; then
  echo "# NO DNS RECORD. On the viewing PC, map the name (Administrator PowerShell) and trust the demo CA:"
  echo "#   bash ops/hosted-demo/local-ca.sh commands <your CA dir> $RUN_ID      (prints the exact add and remove commands; runs none)"
  echo "#   hosts line: $ELASTIC_IP $DEMO_HOST"
else
echo "# DNS (yours to do now; the database takes minutes to create anyway):"
echo "#   create   $DEMO_HOST   A   $ELASTIC_IP   TTL 60"
echo "# 30-certificate.sh checks that the name resolves to this address before it goes on."
fi
echo "################################################################################"
write_run_env

set_ready_artifacts
ready_gate

# ---- the database: created ONLY after the host passed its readiness command -----------------------------------------------------------
say "DB subnet group and parameter group (logging none/panic and track_utility=0 while any password is sent; 40-stages.sh sets ddl/error afterwards)"
awsr rds create-db-subnet-group --db-subnet-group-name "$DBSUBNETGRP" --db-subnet-group-description "hrp demo private subnets" \
  --subnet-ids "$SUBNET_PRIV_A" "$SUBNET_PRIV_B" --tags "Key=Project,Value=$PROJECT" "Key=RunId,Value=$RUN_ID" >/dev/null
rec DBSUBNETGRP_NAME "$DBSUBNETGRP"
awsr rds create-db-parameter-group --db-parameter-group-name "$PGROUP" --db-parameter-group-family postgres16 \
  --description "hrp demo parameters" --tags "Key=Project,Value=$PROJECT" "Key=RunId,Value=$RUN_ID" >/dev/null
rec PGROUP_NAME "$PGROUP"
awsr rds modify-db-parameter-group --db-parameter-group-name "$PGROUP" --parameters \
  "ParameterName=rds.force_ssl,ParameterValue=1,ApplyMethod=immediate" \
  "ParameterName=log_statement,ParameterValue=none,ApplyMethod=immediate" \
  "ParameterName=log_min_error_statement,ParameterValue=panic,ApplyMethod=immediate" \
  "ParameterName=log_min_duration_statement,ParameterValue=-1,ApplyMethod=immediate" \
  "ParameterName=pg_stat_statements.track_utility,ParameterValue=0,ApplyMethod=immediate" >/dev/null

say "master password (local file, never on a command line; passed with file://)"
printf '%s' "$(openssl rand -hex 24)" > "$RUN_DIR/master.pw"
say "RDS instance (PostgreSQL $ENGINE_VERSION, $DB_CLASS, ${DB_STORAGE_GIB} GiB gp3, private, no automated backups, no Multi-AZ)"
read -r DBI_RES DBI_ARN <<<"$(awsr rds create-db-instance \
  --db-instance-identifier "$DB_ID" --engine postgres --engine-version "$ENGINE_VERSION" \
  --db-instance-class "$DB_CLASS" --storage-type gp3 --allocated-storage "$DB_STORAGE_GIB" --storage-encrypted \
  --master-username demo_master --master-user-password "$(fileurl "$RUN_DIR/master.pw")" \
  --db-subnet-group-name "$DBSUBNETGRP" --vpc-security-group-ids "$SG_DB" --db-parameter-group-name "$PGROUP" \
  --no-publicly-accessible --backup-retention-period 0 --no-multi-az --no-auto-minor-version-upgrade --no-deletion-protection \
  --monitoring-interval 0 --no-enable-performance-insights --no-enable-iam-database-authentication --port 5432 \
  --tags "Key=Project,Value=$PROJECT" "Key=RunId,Value=$RUN_ID" "Key=ExpiresBy,Value=$EXPIRES_BY" "Key=Name,Value=$NAME" \
  --query 'DBInstance.[DbiResourceId,DBInstanceArn]' --output text)"
rec DBI_RESOURCE_ID "$DBI_RES"; rec DB_ARN "$DBI_ARN"
[ "$DBI_ARN" = "$DB_ARN_EXPECTED" ] || die "the database ARN differs from the expected one (expected $DB_ARN_EXPECTED); run 90-teardown.sh"
awsr s3 cp "$(lp "$RUN_DIR/master.pw")" "s3://$BUCKET/secrets/master.pw" --only-show-errors   # the FIRST upload of any database password; removed by 40-stages.sh once the host has read it
echo "   >>> RDS is being created: $DB_ID (resource id $DBI_RESOURCE_ID)."

say "waiting for the database to become available (usually 5 to 15 min)"
awsr rds wait db-instance-available --db-instance-identifier "$DB_ID"
read -r DBHOST CAID ENGV CLS STG GIB PUB ENC MAZ BKP DEL <<<"$(awsr rds describe-db-instances --db-instance-identifier "$DB_ID" \
  --query 'DBInstances[0].[Endpoint.Address,CACertificateIdentifier,EngineVersion,DBInstanceClass,StorageType,AllocatedStorage,PubliclyAccessible,StorageEncrypted,MultiAZ,BackupRetentionPeriod,DeletionProtection]' --output text)"
rec DB_HOST "$DBHOST"; rec DB_CA_ID "$CAID"
[ "$ENGV" = "$ENGINE_VERSION" ] && [ "$CLS" = "$DB_CLASS" ] && [ "$STG" = gp3 ] && [ "$GIB" = "$DB_STORAGE_GIB" ] && [ "$PUB" = False ] \
  && [ "$ENC" = True ] && [ "$MAZ" = False ] && [ "$BKP" = 0 ] && [ "$DEL" = False ] || die "the created instance does not match the pins: $ENGV $CLS $STG $GIB public=$PUB enc=$ENC multi=$MAZ backup=$BKP del=$DEL"
write_run_env
say "created and pinned settings confirmed (engine $ENGV, CA $DB_CA_ID). Elapsed: $(( ($(date -u +%s) - START_EPOCH) / 60 )) min"
echo "NEXT: 1) the A record (or, for local-ca, the hosts line and CA trust) above   2) bash ops/hosted-demo/20-cognito.sh $RUN_ID   3) bash ops/hosted-demo/30-certificate.sh $RUN_ID   4) bash ops/hosted-demo/40-stages.sh $RUN_ID all"
echo "TEARDOWN (the absolute deadline is $DEADLINE_UTC): bash ops/hosted-demo/90-teardown.sh $RUN_ID"
