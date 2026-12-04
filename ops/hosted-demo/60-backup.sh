#!/usr/bin/env bash
# BACKUP PAIR: one quiesced moment for the database and the payslip volume (docs/hosted-demo-runbook.md, section 7). Creates two snapshots (small storage cost:
# the plan's section 7) tagged with the same BackupId. Usage: 60-backup.sh <run id>
#   1. the backend is stopped (no writer), 2. RDS manual snapshot, 3. EBS snapshot of the data volume, 4. both complete, 5. the backend is started again.
# The backend is restarted even if a snapshot step fails (a trap), and the failure is reported.
. "$(dirname "$0")/lib.sh"
. "$HERE/host-lib.sh"
check_region_env; check_account
pick_run "${1:-}"; load_state
[ "$ACCOUNT_ID" = "$EXPECTED_ACCOUNT_ID" ] || die "this run belongs to a different account"
within_time_box; umask 077
BACKUP_ID="bk-$(date -u +%y%m%d%H%M%S)"
RESUME_NEEDED=no
trap 'rc=$?; if [ "$RESUME_NEEDED" = yes ]; then echo "resuming the backend"; run_host_stage resume >/dev/null || echo "WARN the backend did not restart: run host stage resume"; fi; [ $rc -eq 0 ] || echo "STOPPED (exit $rc). A half-made pair is not a valid backup: $BACKUP_ID" >&2' EXIT
run_host_stage quiesce; RESUME_NEEDED=yes
SNAP="$DB_ID-$BACKUP_ID"
rec BACKUP_RDS_SNAPSHOT "$(awsr rds create-db-snapshot --db-instance-identifier "$DB_ID" --db-snapshot-identifier "$SNAP" \
  --tags "Key=Project,Value=$PROJECT" "Key=RunId,Value=$RUN_ID" "Key=BackupId,Value=$BACKUP_ID" --query DBSnapshot.DBSnapshotIdentifier --output text | tr -d '\r')"
rec BACKUP_EBS_SNAPSHOT "$(awsr ec2 create-snapshot --volume-id "$DATA_VOLUME_ID" --description "hrp-demo $BACKUP_ID" \
  --tag-specifications "ResourceType=snapshot,Tags=[{Key=Name,Value=$NAME-$BACKUP_ID},{Key=Project,Value=$PROJECT},{Key=RunId,Value=$RUN_ID},{Key=ExpiresBy,Value=$EXPIRES_BY},{Key=BackupId,Value=$BACKUP_ID}]" --query SnapshotId --output text | tr -d '\r')"
awsr rds wait db-snapshot-available --db-snapshot-identifier "$BACKUP_RDS_SNAPSHOT"
awsr ec2 wait snapshot-completed --snapshot-ids "$BACKUP_EBS_SNAPSHOT"
rec BACKUP_ID_LAST "$BACKUP_ID"
say "backup pair $BACKUP_ID complete: RDS snapshot $BACKUP_RDS_SNAPSHOT + EBS snapshot $BACKUP_EBS_SNAPSHOT (valid only as a pair)"
