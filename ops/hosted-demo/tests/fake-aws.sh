#!/usr/bin/env bash
# STAND-IN for the AWS CLI, used only by the offline tests: it appends the arguments to $FAKE_LOG, answers from canned values, keeps a tiny amount of state
# in $FAKE_DIR (the host security group's inbound rules, whether RDS "exists", uploaded keys) and contacts nothing. Scenarios: $FAKE_SCENARIO.
a="$*"; echo "$a" >> "$FAKE_LOG"
# FAKE_FAIL_CALL=<text>: any call containing it fails (exit 254, a synthetic error), AFTER being logged: for the partial-failure tests
if [ -n "${FAKE_FAIL_CALL:-}" ] && [[ "$a" == *"$FAKE_FAIL_CALL"* ]]; then echo "synthetic failure injected by the offline test" >&2; exit 254; fi
# FAKE_GONE_CALL=<text>: any call containing it answers NoSuchEntity (the resource is already gone)
if [ -n "${FAKE_GONE_CALL:-}" ] && [[ "$a" == *"$FAKE_GONE_CALL"* ]]; then echo "An error occurred (NoSuchEntity) when calling the operation: The role policy with name does not exist." >&2; exit 254; fi
# FAKE_COGNITO=1: the stateful Cognito model of fake-cognito.sh answers the cognito-idp commands it knows (exit 99 = not its command: the cases below apply)
if [ -n "${FAKE_COGNITO:-}" ] && [[ "$a" == *"cognito-idp "* ]]; then bash "$(dirname "$0")/fake-cognito.sh" "$@"; rc=$?; [ "$rc" -ne 99 ] && exit "$rc"; fi
nid() { local c; c="$(cat "$FAKE_DIR/ctr" 2>/dev/null || echo 0)"; c=$((c+1)); echo "$c" > "$FAKE_DIR/ctr"; printf '%03d' "$c"; }
sc="${FAKE_SCENARIO:-ok}"
kind_of() { sed -E 's#.*ssm-([a-z0-9-]+)\.json.*#\1#' <<<"$a"; }
case "$a" in
  "--version"*) echo "aws-cli/2.99.0 stand-in"; exit 0 ;;
  *"sts get-caller-identity"*) echo "${FAKE_ACCOUNT:-123456789012}" ;;
  *"describe-orderable-db-instance-options"*) echo "gp3 20 65536" ;;
  *"describe-db-engine-versions"*) echo postgres16 ;;
  *"describe-certificates"*) echo rds-ca-rsa2048-g1 ;;
  *"describe-availability-zones"*) echo available ;;
  *"describe-instance-type-offerings"*) echo 1 ;;
  *"length(Vpcs)"*|*"length(InternetGateways)"*) echo 0 ;;
  *"ec2 create-vpc"*) echo "vpc-t$(nid)" ;;
  *"create-internet-gateway"*) echo "igw-t$(nid)" ;;
  *"ec2 create-subnet"*) echo "subnet-t$(nid)" ;;
  *"ec2 create-route-table"*) echo "rtb-t$(nid)" ;;
  *"associate-route-table"*) echo "rtbassoc-t$(nid)" ;;
  *"ec2 create-security-group"*) echo "sg-t$(nid)" ;;
  *"authorize-security-group-ingress"*)
      if [[ "$a" == *"CidrIp="* ]]; then p="$(sed -E 's/.*FromPort=([0-9]+).*/\1/' <<<"$a")"; c="$(sed -E 's/.*CidrIp=([^,}]+).*/\1/' <<<"$a")"; echo "$p $c" >> "$FAKE_DIR/ingress"; fi ;;
  *"revoke-security-group-ingress"*)
      if [[ "$a" == *"CidrIp="* ]]; then p="$(sed -E 's/.*FromPort=([0-9]+).*/\1/' <<<"$a")"; [ -f "$FAKE_DIR/ingress" ] && { grep -v "^$p " "$FAKE_DIR/ingress" > "$FAKE_DIR/ingress.n"; mv "$FAKE_DIR/ingress.n" "$FAKE_DIR/ingress"; }; fi ;;
  *"describe-security-groups"*"IpPermissions[].[FromPort"*) [ -f "$FAKE_DIR/ingress" ] && tr ' ' '\t' < "$FAKE_DIR/ingress" ;;
  *"describe-security-groups"*"length(IpPermissions)"*) echo "1 1" ;;
  *"ssm get-parameter"*) echo ami-test ;;
  *"ec2 create-volume"*) echo "vol-d$(nid)" ;;
  *"ec2 attach-volume"*|*"wait volume-available"*) : ;;
  *"ec2 run-instances"*) echo i-t0001 ;;
  *"BlockDeviceMappings[0].Ebs.VolumeId"*) echo "vol-t0001 eni-t0001" ;;
  *"allocate-address"*) echo "eipalloc-t0001 198.51.100.7" ;;
  *"associate-address"*) echo "eipassoc-t0001" ;;
  *"describe-addresses"*) [ "$sc" = lingering-eip ] && echo eipalloc-t0001 ;;
  *"State.Name,IamInstanceProfile.Arn"*) echo "running arn:aws:iam::123456789012:instance-profile/leak-check 203.0.113.9 required" ;;
  *"describe-instance-status"*) echo "ok ok" ;;
  *"ssm describe-instance-information"*PingStatus,AgentVersion*) [ "$sc" = ssm-offline ] && echo None || echo "Online 3.3 Amazon Linux" ;;
  *"ssm describe-instance-information"*) [ "$sc" = ssm-offline ] && echo None || echo Online ;;
  *"list-attached-role-policies"*) echo 1 ;;
  *"describe-route-tables"*"Routes[?DestinationCidrBlock"*) echo igw-t0001 ;;
  *"get-console-output"*) printf 'boot ok\namazon-ssm-agent: register failed token=SECRETTOKEN123 at 203.0.113.9\ndocker: not started\n' ;;
  *"ssm send-command"*) [ "$sc" = send-refused ] && { echo "AccessDenied: ssm:SendCommand" >&2; exit 254; }; kind_of > "$FAKE_DIR/lastkind"
      k0="$(cat "$FAKE_DIR/lastkind")"   # FAKE_FAIL_ONCE=<stage>: the first run of that stage fails, the next one succeeds
      if [ "${FAKE_FAIL_ONCE:-}" = "$k0" ]; then n="$(cat "$FAKE_DIR/once-n" 2>/dev/null || echo 0)"; echo $((n+1)) > "$FAKE_DIR/once-n"; if [ "$n" -eq 0 ]; then : > "$FAKE_DIR/failnow"; else rm -f "$FAKE_DIR/failnow"; fi; fi
      echo cmd-0001 ;;
  *"get-command-invocation"*"--query Status"*)
      [[ "$sc" == *ssm-running* ]] && { echo InProgress; exit 0; }   # the remote command never finishes (for the interruption test)
      k="$(cat "$FAKE_DIR/lastkind" 2>/dev/null)"
      if [ "$k" = ready ]; then case "$sc" in ready-fails) echo Failed;; *) echo Success;; esac
      elif [ "${FAKE_FAIL_STAGE:-}" = "$k" ] || { [ "${FAKE_FAIL_ONCE:-}" = "$k" ] && [ -f "$FAKE_DIR/failnow" ]; }; then echo Failed; else echo Success; fi ;;
  *"get-command-invocation"*"StandardOutputContent"*)
      k="$(cat "$FAKE_DIR/lastkind" 2>/dev/null)"
      if [ "$k" = ready ]; then
        case "$sc" in
          ready-fails) printf 'PASS session manager command ran (user root, x86_64)\nFAIL docker daemon does not answer after 5 minutes (systemd says: failed; user-data log lines: 4)\n' ;;
          ready-nocompose) printf 'PASS session manager command ran (user root, x86_64)\nPASS docker daemon answers (server 25.0)\nFAIL docker compose plugin missing\n' ;;
          *) printf 'PASS session manager command ran (user root, x86_64)\nPASS docker daemon answers (server 25.0)\nPASS docker compose plugin present (v2)\nPASS staged images/migrate.tar.gz: readable\n' ;;
        esac
      elif [ "${FAKE_FAIL_STAGE:-}" = "$k" ] || { [ "${FAKE_FAIL_ONCE:-}" = "$k" ] && [ -f "$FAKE_DIR/failnow" ]; }; then printf 'PASS stage %s started\nFAIL stage %s did not complete\n' "$k" "$k"
      else printf 'PASS stage %s ran\n' "$k"; fi ;;
  *"get-command-invocation"*"StandardErrorContent"*) echo "host-side stderr line" ;;
  *"rds create-db-instance"*) : > "$FAKE_DIR/rds_created"; rm -f "$FAKE_DIR/rds_deleted"; id="$(sed -E 's/.*--db-instance-identifier ([^ ]+).*/\1/' <<<"$a")"; echo "db-FAKERESOURCE arn:aws:rds:ap-southeast-1:123456789012:db:$id" ;;
  *"Endpoint.Address"*) echo "db.fake.invalid rds-ca-rsa2048-g1 16.16 db.t4g.micro gp3 20 False True False 0 False" ;;
  *"rds delete-db-instance"*) : > "$FAKE_DIR/rds_deleted" ;;
  *"rds describe-db-instances"*"DBInstanceStatus"*) if [ -f "$FAKE_DIR/rds_created" ] && [ ! -f "$FAKE_DIR/rds_deleted" ]; then echo available; else echo "An error occurred (DBInstanceNotFound) when calling DescribeDBInstances" >&2; exit 254; fi ;;
  *"rds describe-db-instances"*"ParameterApplyStatus"*) echo in-sync ;;
  *"rds describe-db-instances"*) [ -f "$FAKE_DIR/rds_created" ] && [ ! -f "$FAKE_DIR/rds_deleted" ] && echo "$FAKE_DBID" ;;
  *"rds describe-db-snapshots"*) cat "$FAKE_DIR/rsnaps" 2>/dev/null ;;
  *"ec2 describe-snapshots"*) cat "$FAKE_DIR/esnaps" 2>/dev/null ;;
  *"rds create-db-snapshot"*) s="$(sed -E 's/.*--db-snapshot-identifier ([^ ]+).*/\1/' <<<"$a")"; echo "$s" >> "$FAKE_DIR/rsnaps"; echo "$s" ;;
  *"ec2 create-snapshot"*) [ "$sc" = ebs-snapshot-fails ] && { echo "SnapshotCreationPerVolumeRateExceeded" >&2; exit 254; }; echo snap-t0001 > "$FAKE_DIR/esnaps"; echo snap-t0001 ;;
  *"rds delete-db-snapshot"*) : > "$FAKE_DIR/rsnaps" ;;
  *"ec2 delete-snapshot"*) rm -f "$FAKE_DIR/esnaps" ;;
  *"rds delete-db-parameter-group"*|*"rds delete-db-subnet-group"*) [ -f "$FAKE_DIR/rds_created" ] || { echo "DBParameterGroupNotFound / DBSubnetGroupNotFoundFault" >&2; exit 254; } ;;
  *"describe-network-interfaces"*"length("*) echo 0 ;;
  *"cognito-idp create-user-pool-client"*) echo "t1client0123456789abcdef CLIENTSECRET0123456789ABCDEFGHIJ" ;;
  *"cognito-idp create-user-pool-domain"*) d="$(sed -E 's/.*--domain ([^ ]+).*/\1/' <<<"$a")"; echo "$d" > "$FAKE_DIR/pool_domain" ;;
  *"cognito-idp delete-user-pool-domain"*) [ -s "$FAKE_DIR/pool_domain" ] || { echo "An error occurred (ResourceNotFoundException) when calling the DeleteUserPoolDomain operation: domain does not exist" >&2; exit 254; }; rm -f "$FAKE_DIR/pool_domain" ;;
  *"cognito-idp describe-user-pool-domain"*)   # the pool id while THAT domain exists, None once it is gone (the real CLI prints None for a domain that is not there)
      d="$(sed -E 's/.*--domain ([^ ]+).*/\1/' <<<"$a")"; if [ -s "$FAKE_DIR/pool_domain" ] && [ "$(cat "$FAKE_DIR/pool_domain")" = "$d" ]; then echo "ap-southeast-1_Tpool01"; else echo None; fi ;;
  *"cognito-idp describe-user-pool "*"UserPool.Name"*)   # the pool's name (FAKE_POOL_NAME overrides it: "the id belongs to a different pool"); NotFound once the pool was deleted
      [ -e "$FAKE_DIR/pool_deleted" ] && { echo "An error occurred (ResourceNotFoundException) when calling the DescribeUserPool operation: User pool does not exist." >&2; exit 254; }
      echo "${FAKE_POOL_NAME-$(cat "$FAKE_DIR/pool_name" 2>/dev/null)}" ;;
  *"cognito-idp describe-user-pool "*"UserPool.Domain"*) if [ -s "$FAKE_DIR/pool_domain" ]; then cat "$FAKE_DIR/pool_domain"; else echo None; fi ;;
  *"cognito-idp delete-user-pool "*) [ -s "$FAKE_DIR/pool_domain" ] && { echo "An error occurred (InvalidParameterException) when calling the DeleteUserPool operation: The user pool cannot be deleted while a domain is attached" >&2; exit 254; }; : > "$FAKE_DIR/pool_deleted" ;;
  *"cognito-idp admin-create-user"*"--cli-input-json"*)   # input from a private JSON file: keep a copy for the test (it is deleted by the script), answer by what the file names
      f="$(sed -E 's#.*--cli-input-json file://([^ ]+).*#\1#' <<<"$a")"; [ -s "$f" ] || { echo "the input file is missing or empty" >&2; exit 252; }
      cp "$f" "$FAKE_DIR/create-input.json"; ls "$f" >/dev/null 2>&1 && echo "present" > "$FAKE_DIR/create-input.seen"
      if [ -n "${FAKE_BAD_SUB:-}" ]; then echo None; else case "$(cat "$f")" in *real-admin*) echo "99999999-bbbb-cccc-dddd-eeeeeeeeeeee" ;; *) echo "dddddddd-bbbb-cccc-dddd-eeeeeeeeeeee" ;; esac; fi ;;
  *"cognito-idp admin-create-user"*)   # in an email pool the response carries the stable identifier (sub); a username pool prints nothing (the scripts read it with admin-get-user)
      if [[ "$a" == *"User.Attributes"* ]] && [ -n "${FAKE_BAD_SUB:-}" ]; then echo None; elif [[ "$a" == *"User.Attributes"* ]]; then case "$a" in *real-admin*) echo "99999999-bbbb-cccc-dddd-eeeeeeeeeeee" ;; *demo-admin*) echo "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee" ;; *demo-officer*) echo "bbbbbbbb-bbbb-cccc-dddd-eeeeeeeeeeee" ;; *) echo "dddddddd-bbbb-cccc-dddd-eeeeeeeeeeee" ;; esac; fi ;;
  *"cognito-idp admin-set-user-password"*)
      if [ -e "$FAKE_DIR/email_pool" ]; then f="$(sed -E 's#.*--cli-input-json file://([^ ]+).*#\1#' <<<"$a")"; u="$(sed -E 's/.*"Username":"([^"]*)".*/\1/' "$f" 2>/dev/null)"
        [[ "$u" =~ ^[0-9a-f-]{36}$ ]] || { echo "An error occurred (UserNotFoundException) when calling the AdminSetUserPassword operation: in an email-sign-in pool the stable identifier (sub) is required here, not the email" >&2; exit 254; }; fi ;;
  *"cognito-idp admin-delete-user"*)
      if [ -e "$FAKE_DIR/email_pool" ]; then u="$(sed -E 's/.*--username ([^ ]+).*/\1/' <<<"$a")"
        [[ "$u" =~ ^[0-9a-f-]{36}$ ]] || { echo "An error occurred (UserNotFoundException) when calling the AdminDeleteUser operation: in an email-sign-in pool the stable identifier (sub) is required here, not the email" >&2; exit 254; }; fi ;;
  *"cognito-idp create-user-pool"*)
      # --user-pool-tags is a MAP: the real CLI takes ONE shorthand token (Key=Value,Key=Value). A second space-separated token is "Unknown options" (the first live run).
      if [[ "$a" == *"--user-pool-tags "* ]]; then t="${a#*--user-pool-tags }"; t="${t%% --*}"
        case "$t" in *" "*) echo "Unknown options: ${t#* }" >&2; exit 252;; esac
        [[ "$t" =~ ^[^=,\ ]+=[^,\ ]*(,[^=,\ ]+=[^,\ ]*)*$ ]] || { echo "Parameter validation failed: Error parsing parameter '--user-pool-tags': Expected: '=', received: ' ' for input: $t" >&2; exit 252; }
      fi
      sed -E 's/.*--pool-name ([^ ]+).*/\1/' <<<"$a" > "$FAKE_DIR/pool_name"; rm -f "$FAKE_DIR/pool_deleted"
      [[ "$a" == *"--username-attributes email"* ]] && : > "$FAKE_DIR/email_pool"      # remembered: the guards above then require the sub where the email is not accepted
      echo "ap-southeast-1_Tpool01" ;;
  *"cognito-idp create-managed-login-branding"*)   # remembers HOW the style was made: from the repository's own settings and assets, or Cognito's provided (AWS default) values
      if [[ "$a" == *"--use-cognito-provided-values"* ]]; then echo provided > "$FAKE_DIR/branding_mode"
      else sf="$(sed -E 's#.*--settings file://([^ ]+).*#\1#' <<<"$a")"; af="$(sed -E 's#.*--assets file://([^ ]+).*#\1#' <<<"$a")"
        { [ -s "$sf" ] && [ -s "$af" ] && [ "$(head -c1 "$af")" = "[" ] && [[ "$(cat "$af")" == *'"Category":"FORM_LOGO"'* ]]; } || { echo "Parameter validation failed: unreadable settings or assets" >&2; exit 252; }
        echo custom > "$FAKE_DIR/branding_mode"; fi
      echo "11111111-2222-3333-4444-555555555555" ;;
  *"cognito-idp describe-managed-login-branding-by-client"*)   # UseCognitoProvidedValues, then one value per path in the query; the stand-in reads the repository's checks.tsv for what a faithful Cognito would return
      [[ "$a" == *"--return-merged-resources"* ]] || { echo "the read-back must ask for the merged resources" >&2; exit 252; }
      n=$(grep -o "ManagedLoginBranding.Settings" <<<"$a" | wc -l)
      if [ "$(cat "$FAKE_DIR/branding_mode" 2>/dev/null)" != custom ] || [ -n "${FAKE_BRANDING_DEFAULT:-}" ]; then printf 'True'; for ((k=0;k<n;k++)); do printf '\tNone'; done; echo
      else printf 'False'; k=0
        for pp in $(grep -o "ManagedLoginBranding\.Settings\.[A-Za-z0-9.]*" <<<"$a" | sed 's/^ManagedLoginBranding\.Settings\.//'); do k=$((k+1))
          vv="$(awk -F'\t' -v p="$pp" '$1==p{print $2; exit}' "${FAKE_BRANDING_CHECKS:?FAKE_BRANDING_CHECKS is not set: the stand-in needs the repository checks.tsv}")"; [ -n "$vv" ] || vv=None          # a path Cognito's schema lacks: the CLI prints None
          [ "${FAKE_BRANDING_OMIT:-}" != "$pp" ] || vv=None
          if [ "${FAKE_BRANDING_DRIFT:-}" = "$k" ]; then vv="ffffffff"; fi; case "$vv" in true) vv=True;; false) vv=False;; esac; printf '\t%s' "$vv"; done; echo; fi ;;
  *"cognito-idp admin-get-user"*)
      if [ -e "$FAKE_DIR/email_pool" ]; then u="$(sed -E 's/.*--username ([^ ]+).*/\1/' <<<"$a")"
        [[ "$u" =~ ^[0-9a-f-]{36}$ ]] || { echo "An error occurred (UserNotFoundException) when calling the AdminGetUser operation: in an email-sign-in pool the stable identifier (sub) is required here, not the email" >&2; exit 254; }; fi
      case "$a" in *demo-officer*) echo "bbbbbbbb-bbbb-cccc-dddd-eeeeeeeeeeee" ;; *demo-employee*) echo "cccccccc-bbbb-cccc-dddd-eeeeeeeeeeee" ;; *) echo "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee" ;; esac ;;
  *"cognito-idp list-user-pools"*) : ;;
  *"s3api head-object"*)
      if [ "$sc" = tls-lingers ] && [[ "$a" == *"secrets/tls/"* ]]; then echo 100
      elif [ "$sc" = officer-lingers ] && [[ "$a" == *"secrets/officer.env"* ]]; then echo 100
      elif [[ "$sc" == *head-inconclusive* ]] && [[ "$a" == *"secrets/officer.env"* ]]; then echo "An error occurred (403) when calling the HeadObject operation: Forbidden" >&2; exit 254
      else echo "An error occurred (404) when calling the HeadObject operation: Not Found" >&2; exit 254; fi ;;
  *"s3 rm"*) if [[ "$sc" == *s3rm-fails* ]] && [[ "$a" == *"secrets/officer.env"* ]]; then echo "AccessDenied: s3:DeleteObject" >&2; exit 254; fi ;;
  *) : ;;
esac
exit 0
