# Disposable RDS rehearsal: Git Bash runbook for the owner (current instructions; executed in four live runs)

> **Document type: current operational instructions with run history** (sections 11a to 11d record the live runs). Map: [hosted-and-aws-guide.md](hosted-and-aws-guide.md).
>
> **Status as of 2026-12-21.** The scripts have run against AWS in four live runs on 2026-12-04 (results: [rds-rehearsal-plan.md](rds-rehearsal-plan.md) section 9b; the fourth passed; billing pending) and underpin the demo launches. The statements below that nothing has run, and the "Not executed against AWS" limit in section 11, are the original text from before those runs.
>
> *Original opening, kept:* "Nothing in this runbook has been run against AWS. No AWS call was made while preparing it, no resource exists, and nothing is committed."
 The scripts are in `ops/rds-rehearsal/`; the approved scope, resources, estimate and permissions are in
`docs/rds-rehearsal-plan.md`. You run these commands, from the repository root in Git Bash, only after you approve the spend.

| Pinned | Value |
|---|---|
| Region | `ap-southeast-1` (Singapore); every AWS call goes through one wrapper that adds `--region ap-southeast-1` |
| Database | PostgreSQL **16.16**, **db.t4g.micro**, Single-AZ, **20 GiB gp3**, encrypted, private, backups off (from your orderability check; preflight re-confirms it read-only) |
| Limits | **six hours** from the first resource; **USD 2 authorization ceiling before credits**; the estimate is about USD 0.30 for six hours |

## 0. Standalone RDS deletion (keep this open; it needs no runner, no agent, no repository state)
RDS is the resource that bills most. If anything fails, this deletes it using only your own sign-in:
```bash
export AWS_PROFILE=<your profile name>        # a profile NAME only; never paste keys
aws rds describe-db-instances --region ap-southeast-1 --no-cli-pager \
  --query "DBInstances[?starts_with(DBInstanceIdentifier,'hrp-rds-rehearsal-')].[DBInstanceIdentifier,DBInstanceStatus,DbiResourceId,TagList[?Key=='ExpiresBy']|[0].Value]" --output table
DB_ID=hrp-rds-rehearsal-rYYMMDDHHMM-xxxxxx    # paste from the table above, or from .local/rds-rehearsal/LAST_RUN
case "$DB_ID" in hrp-rds-rehearsal-r*) aws rds delete-db-instance --region ap-southeast-1 --no-cli-pager \
  --db-instance-identifier "$DB_ID" --skip-final-snapshot --delete-automated-backups --query DBInstance.DBInstanceStatus --output text ;;
  *) echo "refusing: not a rehearsal instance" ;; esac
```
It prints `deleting`. The last column is the run's absolute teardown deadline (the `ExpiresBy` tag).

**The absolute deadline.** `10-create.sh` computes `DEADLINE_UTC` (start + six hours) and records it in `state.env` and
`.local/rds-rehearsal/<run id>/DEADLINE.txt`, and prints it in a banner, **before the confirmation prompt and before the first create call**.
It is the one instant used everywhere: the runbook, the check that every stage runs before it (a stage refuses to start after it), the
`ExpiresBy` tag on every resource, and the runner's fallback timers.

**The runner's fallback, and what stays yours if the runner fails.** Timers started at boot are computed from the absolute deadline, not from
boot time: at the deadline the runner deletes the RDS instance (its role may delete only that one instance), and 15 minutes later it powers
off, which terminates the instance (its root volume is deleted and its public IPv4 is released). It is a safety net only:
- It runs only if the runner is alive and booted. If the runner crashed, was stopped, never came online or its timer did not start,
  **nothing deletes RDS: you delete it with the command above, and do not wait for the deadline.**
- Even when it works it deletes only RDS and the runner. **You still run `90-teardown.sh <run id>`** for the parameter group, DB subnet
  group, security groups, route tables, subnets, internet gateway, VPC, S3 bucket (images and report), IAM role and instance profile, and
  the local secret file; then `95-verify-gone.sh`; then the billing checks. Those leftovers cost almost nothing, but the VPC and IAM
  objects stay in the account until you remove them.
- If the runner has failed, also terminate it (teardown does) so its disk and public address stop billing.
The full teardown is section 8.

## 1. Before you start (nothing is created)
1. **Credentials stay out of commands and output.** Sign in however you normally do (a profile or SSO). The scripts never print keys,
   secrets, passwords or the synthetic subject. Nothing here asks you to paste a secret.
2. Choose who runs it: you with your own sign-in, or an agent under the scoped role of plan section 9 (the permission list is there).
3. In Git Bash, from the repository root:
```bash
export AWS_PROFILE=<your profile name>
export EXPECTED_ACCOUNT_ID=<the 12-digit account id this run must use>
unset AWS_REGION AWS_DEFAULT_REGION            # the scripts pin the region; a different value is refused
```
Requirements: AWS CLI **v2**, Docker, `openssl`, `curl`, `gzip`, `date` (GNU). The scripts convert paths for a native Windows CLI.

**The first AWS command you run** is the read-only preflight of section 2, `bash ops/rds-rehearsal/00-preflight.sh`, after the three
`export`/`unset` lines above. (`05-build-images.sh` and `06-local-launch-guards.sh` need no AWS at all and can be run before it.)

## 2. Read-only preflight (no write)
```bash
bash ops/rds-rehearsal/00-preflight.sh
```
Checks, with `Describe`/`Get`/`List` calls only: the CLI version; the account equals `EXPECTED_ACCOUNT_ID` (only the last four digits are
printed); the `file://` form works with your CLI; PostgreSQL 16.16 + db.t4g.micro + gp3 20 GiB is orderable and the parameter group
family is `postgres16`; both availability zones and the runner type are offered; VPC and internet-gateway quotas have room; **nothing
named or tagged `hrp-rds-rehearsal` already exists** (any leftover stops the run); and whether the image archives exist. It ends with
`preflight passed` or stops with the list of failures.

## 3. Build the two images (local only; no AWS)
```bash
bash ops/rds-rehearsal/05-build-images.sh
```
Builds `hrpayroll-hosted-migrate:local` and `hrpayroll-hosted-backend:local` for `linux/amd64`, verifies the platform, and saves two
archives under `.local/rds-rehearsal/images/` (git-ignored).

## 3b. Launch-path guards (local, offline, free; question A of the TLS checks)
```bash
bash ops/rds-rehearsal/06-local-launch-guards.sh
```
No AWS call and no database. It proves the hosted **launch paths refuse weaker database modes before they connect**: `migrate`, `migrate
flyway`, `provision-maintenance` and `provision-role` run with `DB_TLS_REQUIRED=true` against a host name that can never resolve, with
`PGSSLMODE` set to `prefer`, `allow`, `disable`, `require`, `verify-ca`, unset, and `verify-full` without or with an unreadable root
certificate. Each must exit non-zero with the guard's message ("nothing was sent to the database") and **no** DNS or connection error,
which is what an attempt to connect would have produced. A control run with the correct settings must get past the guard and fail only at
the connection, so the refusals are not vacuous. It also checks the resolved Compose model: every JDBC consumer (backend, operator,
cleanup) uses `sslmode=verify-full` with the mounted CA, no other `sslmode` appears, and `migrate` and `provision-maintenance` set
`PGSSLMODE`, `PGSSLROOTCERT` and `DB_TLS_REQUIRED`. **Not claimed:** the web, operator and cleanup applications do not refuse a weaker
`DB_URL` themselves; their guarantee is the Compose file. RDS plays no part in this check.

## 4. Create (billable; type YES when asked)
```bash
bash ops/rds-rehearsal/10-create.sh
```
Order: account and region check, preflight again, **a unique run id** `rYYMMDDHHMM-xxxxxx`, **the absolute teardown deadline recorded and
printed in a banner**, then the confirmation prompt (which repeats the deadline), then the first create call. All resources are named
`hrp-rds-rehearsal-<run id>`. **Each create call is followed at once by a line in `.local/rds-rehearsal/<run id>/state.env`** (ID recorded
the moment it succeeds). **The order changed after the third run:** (1) VPC, internet gateway, subnets, route tables, security groups; (2) the private
bucket, with the image archives and the runner scripts (no password); (3) role and instance profile; (4) the runner; (5) **the readiness gate: the
runner must register with Session Manager (up to 15 minutes) and complete a harmless readiness command, `runner-ready.sh`, sent through it**; only then (6)
DB subnet group, parameter group, the master password file, the **RDS instance (identifier, `DbiResourceId`, ARN, announced on screen at once)** and the
**first upload of any database password**; then it waits for the database and confirms every pin. The readiness command checks that the command runs,
Docker answers (waits up to 5 minutes for the user-data install), free disk, instance-role credentials, that each staged image archive and runner script
is **the size that was uploaded and can be read** (ranged read), and that outbound HTTPS reaches the RDS trust-store host; it reads no secret, calls no
RDS API and touches no database. **If the runner never registers, or the command fails or prints a FAIL line (or no first PASS line), the script stops
with `STOPPED BEFORE RDS`**: no DB subnet group, parameter group, database or database password exists, and it prints **sanitized diagnostics** (instance
state, whether a profile and a public IPv4 are present as yes/no, EC2 status checks, Session Manager registration, whether the role carries the SSM policy,
whether the public route reaches an internet gateway, the runner group's rule counts, and keyword-filtered console lines with tokens, long strings and
addresses masked). The diagnostics are facts, not a verdict; the cause stays open until they are read. Everything created so far is in `state.env`, so
section 8 works for that run id. The cost of the order: the database no longer provisions in parallel with the runner, so creation takes longer by the
runner's registration time (typically a few minutes) and RDS is billed from a later moment. The runner policy names the database ARN expected from the run id
(it must exist before the database does); the script stops if RDS returns a different ARN. The runner is in the public subnet with a public IPv4 address,
**no inbound rule at all** (outbound only TCP 443 and TCP 5432 to the database group), no key pair, IMDSv2 required; the database is private; the
parameter group sets `rds.force_ssl=1`, the none/panic logging start and `pg_stat_statements.track_utility=0`. Copy the run id and the deadline it prints.
If it stops anywhere, run section 8 for that run id.

## 5. Verify the network and privacy (read-only)
```bash
bash ops/rds-rehearsal/30-verify-network.sh            # defaults to the last run; or pass the run id
```
Its comparisons ignore a trailing carriage return (a native Windows CLI can end text lines with CR LF); `ops/rds-rehearsal/tests/test-network-verifier-crlf.sh` guards that offline.
Passes only if: the runner group has zero inbound rules and exactly the two outbound rules; the database group has exactly one inbound
rule, from the runner group; the private route table has only the local route; no NAT gateway and no VPC endpoint exist; **only the
runner's interface has a public IPv4**; the database is not publicly accessible, is encrypted, single-AZ, in the two private
subnets, pinned to 16.16 / db.t4g.micro / gp3 / 20 GiB with no backups; `rds.force_ssl` is `1`; and your own machine cannot open a TCP
connection to the database. Run it again before teardown.

## 6. Verify migrations, role provisioning, password-safe logs and TLS (on the runner, over Session Manager)
```bash
bash ops/rds-rehearsal/20-checks.sh <run id> all        # = prep step0 setup tls logs   (add: web   for the optional web start)
```
Stages run in order; the six-hour limit is checked before each; a failing stage stops the sequence. Output is only `PASS` / `FAIL` /
`INFO` lines; raw tool output stays in `/run/hrp` (tmpfs) on the runner. The report is saved to `.local/rds-rehearsal/<run id>/report.txt`.

| Stage | What it does and proves |
|---|---|
| `prep` | loads both images from S3, downloads the RDS CA bundle (global, recorded by hash), generates a throwaway wrong CA, reads the master password (the S3 copy is then deleted), generates the migration, runtime and maintenance passwords, a canary and a synthetic subject on the runner. Proves: the endpoint resolves to `10.77.x.x`; the master connects with **verify-full** over TLS (engine 16.16); the server's own report of `rds.force_ssl` is read by a probe that **says what happened** instead of a bare pass/fail: `enabled` (PASS, with the exact value), `disabled` (FAIL, with the exact value), `empty` output, `query failed` (with one sanitized line of the SQL error, withheld if it contains a secret), or not exposed / unexpected value. Only `disabled` fails; the other outcomes are logged as INCONCLUSIVE with their detail, because enforcement is proven by the **separate live check** that RDS rejects a plaintext client (`sslmode=disable`), also run here and again as B2 |
| `step0` | with the parameter group at `log_statement=none` and `log_min_error_statement=panic` (set at creation, asserted on the server first), the master creates `hrpayroll_migrator` (LOGIN, CREATEROLE, non-superuser), the hosted database it owns, and attempts the four `GRANT SET ON PARAMETER` statements. **Records whether RDS accepts them** (runbook item 2). The driver then sets `log_statement=ddl`, `log_min_error_statement=error` and waits for `in-sync` |
| `setup` | positive-control statement (`CREATE ROLE ... PASSWORD '<canary>'`); `migrate` as the migration account (runtime role + Flyway); `flyway_schema_history` all successful with V18 the highest; `provision-maintenance`; role attributes (no superuser, createrole, createdb, replication, bypassrls); both roles log in; a second migrate is a no-op and `migrate flyway` alone works; operator `provision-admin` returns `CREATED` then `NO_CHANGE`; `cleanup` as `hrpayroll_maint` returns `complete=true`. If RDS refused the grants, `migrate` must **fail closed** (that is a pass for the safety property and a finding for you) and the run stops |
| `tls` | **What RDS and the client do (question B; the launch-path guards are section 3b).** B1: psql sessions as migrator, runtime and maintenance connect with verify-full and are TLS (`pg_stat_ssl`). B2: **RDS rejects plaintext** (`sslmode=disable`, server message about no encryption). B3: **verify-full fails with the wrong host name or the wrong CA**, each with its reason checked, for psql, Flyway, operator and cleanup (a client-side verification result, not a server rule). B4, informational: a client using `sslmode=prefer` is **accepted** when it negotiates TLS. RDS is not expected to refuse it; the protection against `prefer` is the launch-path guard of 3b and `verify-full`, not the server |
| `logs` | downloads the RDS log files and counts. **Positive control:** the canary **must** appear in the RDS log (proves a password statement would be logged). Then **0 occurrences** of the master, migration, runtime and maintenance passwords in the RDS log and in all container output, none of the synthetic subject, no admin email. `pg_stat_statements` (created here) is **audited by counts and statement type only, never text**, and a zero count is accepted only if `track_utility` reads `off`, the statistics were **not reset** after step 0 began (a reset can never establish a pass, and no script performs one), nothing was evicted and the view is not empty; otherwise the verdict is `leak` or a named inconclusive state. The second run found one migration-password entry here (the step-0 `CREATE ROLE ... PASSWORD`, stored verbatim because utility text is not normalised while `track_utility=on`); step 0 now turns it off and verifies it in the same session first, and `setup` refuses unless the server value is off. The RDS log canary stays a separate positive control for the log |
| `web` (optional) | starts the backend as `hrpayroll_app` under verify-full with synthetic `https://idp.invalid` settings (health UP expected; if it fails for a non-TLS reason it is reported as such) and again with a wrong CA (must exit with a verification error) |

Read the report before teardown. It holds names, flags and counts only.

## 6b. Offline checks of the scripts themselves (no AWS, no database, no Docker)
```bash
bash ops/rds-rehearsal/tests/run-all.sh
```
Shell syntax of every script; the setting probe (48 checks: enabled with `on`/`1`/`true`, CRLF input, disabled, empty output, query failure,
not exposed, unexpected value, long and control-character errors, and that a secret in an error or value is withheld), plus the runner's real
`rds.force_ssl` verdict function driven by those outcomes; and the network verifier's carriage-return normalization (20 checks, LF and CRLF
fake CLI output, and injected deviations that must still fail). Removing the normalization from a copy of the verifier makes the CRLF checks
fail, so the check is not vacuous. `20-checks.sh` now uploads the current `runner-checks.sh` and `probe-lib.sh` before every stage, so a fixed
script is what a re-run uses.

Also `tests/test-create-order.sh` (about 70 seconds; stand-in `aws` that records every call and contacts nothing): a healthy run sends the readiness command
after the runner is launched and **before** any RDS create call, and the first database password appears only in the create-db-instance call and then the upload,
both after it; the readiness payload contains no RDS call, no psql, no secret path; the absolute deadline is recorded before the first create call and used by the
runner timers; the database is private; the parameter group keeps `rds.force_ssl=1`, none/panic and `track_utility=0`. Five failure cases (the runner never
registers, the command fails, the command succeeds with a FAIL line, it succeeds with no output, SendCommand is refused) each stop with `STOPPED BEFORE RDS`, make no
RDS create or modify call, upload no password, leave no local password file, print diagnostics free of ARNs, addresses, tokens and secrets, and leave `state.env` complete. Then
`90-teardown.sh` runs on the partial run: exits 0, terminates the recorded runner, issues no database delete (none exists), and removes the bucket, role and VPC. Run against
the old create order, the same test fails (68 checks in all, still 68 at this revision).

Also `tests/test-pgss-utility.sh` (about 30 seconds, needs the local `postgres:16-alpine` image and Docker; it skips if absent; no AWS): reproduces the `pg_stat_statements`
match with synthetic canaries and names the source by counts and statement type, shows session-level `track_utility=off` prevents it, shows the guard
refuses (exit 3, role not created) when the protection cannot be verified, shows a server-level `off` lets a non-superuser pass the guard, and shows the audit rejects
zero counts after a statistics reset, with tracking on, after eviction and with unreadable secrets (37 checks when written; **69** at this revision after later sections were added, per the CI run recorded in the demo runbook ledger).

## 7. Time-box and the absolute deadline
`DEADLINE_UTC` (start + six hours) is recorded before the first create call (section 4) and is the only limit that counts. Target 3 hours.
Every stage prints the minutes remaining and **refuses to start after the deadline**; teardown never refuses. **Teardown is yours to
trigger: do it as soon as the report is read, and before the deadline.** The runner's fallback (section 0) fires at the deadline and covers
RDS and the runner only.

## 8. Teardown (usable alone; safe after partial creation)
```bash
bash ops/rds-rehearsal/90-teardown.sh <run id>            # asks you to confirm; add --yes to skip the prompt
```
It needs only the CLI, `EXPECTED_ACCOUNT_ID` and the run id (not the runner, the agent or the other scripts), checks the account first,
and uses the **IDs recorded in `state.env`**; for anything whose ID was never recorded it falls back to the deterministic names and to
the tags `Project=hrp-rds-rehearsal` + `RunId=<run id>`. It touches nothing without that run id. Order: request RDS deletion first (no
final snapshot, no retained backups), terminate the runner, wait for RDS to be gone, delete the parameter and subnet groups, empty and
delete the bucket, delete the instance profile and role, then the security-group rules and groups, route tables, subnets, internet
gateway and VPC (after the network interfaces are released). It is **idempotent**: if it reports a failure, run the same command again.
It removes the local master password file and keeps `state.env` (IDs only) for verification and billing.

If the runner or the agent session has failed, you can still: (a) run the command above; (b) run only the standalone RDS delete of
section 0; (c) with no state file at all, run the command above with the run id from the RDS table of section 0 (the identifier is
`hrp-rds-rehearsal-<run id>`).

## 9. Verify deletion by resource ID (read-only)
```bash
bash ops/rds-rehearsal/95-verify-gone.sh <run id>
```
Checks, for every ID in `state.env` and every deterministic name: the DB instance (by identifier **and** by `DbiResourceId`), snapshots and
automated backups, parameter and subnet groups, the runner (`terminated` or not found), volume, interface, security groups, subnets,
route tables, internet gateway, VPC, anything still tagged with the run id, the bucket, role and instance profile, then a tag sweep
(the tagging API can lag; a terminated instance can stay listed for about an hour) and the CloudTrail `DeleteDBInstance` event.
**Repeat it after 24 hours** and keep the output with the run record.

## 10. After teardown: billing data arrives later
Billing lags usage by up to about a day, so a verified teardown proves nothing is running, not that nothing was charged.
1. Right after teardown, note from `state.env` the start time and the deletion time; the expected billed quantities are RDS instance-hours
   and runner hours up to about 6.5 each, public IPv4 hours up to about 6.5, about 20 S3 requests, and no NAT, endpoint, Elastic IP,
   snapshot or backup lines.
2. **At 1 day, 3 days and at month end**, open the Billing console (Bills and the Cost Explorer *screen*; not the Cost Explorer API, which
   charges per request) and filter by date and service (RDS, EC2, VPC public IPv4, S3). Tag filters work only if cost allocation tags
   were activated beforehand (activation is not retroactive), so do not rely on them.
3. Compare **quantities as well as dollars** (credits may show USD 0). Any other line, or any quantity beyond the run window, is a finding:
   re-run `95-verify-gone.sh`, then look up the creator in CloudTrail.
4. **Decision rule:** observed total up to USD 2 (before credits) is within the authorization; above it, tell whoever approved it at once.
5. Until the day-3 check, report the run as "torn down and verified; spend unconfirmed". Record the observed totals in the Result section of `docs/rds-rehearsal-plan.md`.

## 11d. Record of the fourth live run (2026-12-04; passing run)
Facts are the owner's report; I did not see the script's screen output, the AWS console, the teardown output or any bill. This run used the reordered `10-create.sh` (section 4).
- **Passed (owner's report):** creation with the runner registered and ready before RDS existed; **migrations** (Flyway history all success); **role provisioning** (migration, runtime and
  maintenance roles); **verified TLS** (`verify-full` logins and the wrong-host and wrong-CA refusals); **plaintext rejection** (live refusal); and **zero password matches** in the RDS log, the
  container output and `pg_stat_statements`, **with the RDS log canary present** (positive control found). This is the first run with no FAIL.
- **What this shows about earlier open items:** RDS accepted `pg_stat_statements.track_utility=0` and the `logs` audit returned a clean result, so the second run's finding is fixed on RDS as well as locally.
  The third run's Session Manager timeout did not recur; its root cause stays **open** (section 11c), because one good run does not explain one bad run.
- **Verified teardown:** the owner reports teardown was run and verified. I did not see its output (none is stored), so the verification is the owner's.
- **Spend: pending.** Only the billing checks in section 10 confirm it; record the observed totals in the plan's result log.
- **Deployment decision, not a defect of the rehearsal: inherited `CONNECT` on the default `postgres` database.** The maintenance role (`hrpayroll_maint`) can connect to the default `postgres`
  database because PostgreSQL grants `CONNECT` on every database to `PUBLIC` by default, and the role inherits it. It was first seen in the second run (section 11b) and is unchanged. It
  confers no table privileges and the application database is separate, but whether to revoke it (`REVOKE CONNECT ON DATABASE postgres FROM PUBLIC`, which affects every role) or accept
  it is the owner's decision for the real deployment. The rehearsal neither revokes nor depends on it; **not changed here**.

## 11c. Record of the third live run (2026-12-04)
Facts from the local run directory and the owner's report; I did not see the script's screen output, the AWS console or any bill.
- **Window:** started 15:28 local (07:28:47Z); deadline 13:28:47Z (21:28:47 +0800). `state.env` was last written at 15:31 local.
- **What was created, from `state.env`:** the VPC, internet gateway, subnets, route tables and associations, both security groups, DB subnet group, parameter group, the **RDS instance**
  (resource id and ARN recorded), the bucket, role and instance profile (SSM policy attached, role in profile), and the runner with its volume and interface. `DB_HOST` and `run.env`
  were **never recorded**, and the directory holds no `ssm-*.json`, `out-*.txt` or `report.txt`: nothing ran on the runner.
- **Session Manager timeout:** per the owner, the runner did not register within the script's 15-minute wait, so the script stopped. In the old order this happened **after** the RDS
  instance had been created and **after** the master password had been uploaded to the bucket (the password was in the bucket until teardown deleted the bucket).
- **Root cause: open.** The evidence does not establish it: no runner-side log, console output, agent log, EC2 status check or Session Manager registration data was captured at the time,
  and the script printed no diagnostics. What is known: the identical runner design (public subnet, outbound 443 only, same profile and policy) registered within minutes in the second run
  28 minutes earlier, so the design is not impossible in itself; the AMI id and instance were different in this run. Whether it was transient, per-instance, a user-data or Docker problem,
  a networking or IAM propagation problem, or something else is **not known**. The new gate captures the facts (section 4) if it happens again.
- **Verified teardown:** the owner reports teardown was run and verified. In the run directory `master.pw` and `userdata.sh` are absent (teardown's last local step removes them), consistent
  with that, but I did not see the teardown or `95-verify-gone.sh` output (none is stored), so the verification is the owner's.
- **Never ran:** every runner stage (`prep` to `web`), the network verifier's second look, and everything after the wait.
- **Spend:** unconfirmed. RDS was created at about 15:30 local and existed until teardown (the last local file is from 15:54), roughly 25 minutes plus the runner and public IPv4; only the
  billing checks in section 10 confirm the cost.
- **Change made:** the readiness gate and reordering described in section 4, verified with the offline stand-in only. **Still needing a live run:** that the new gate registers and passes
  on a real runner, that `runner-ready.sh` works on Amazon Linux 2023 (Docker wait, `df`, `head-object`, ranged `get-object`, trust-store HEAD), that `ec2 get-console-output` is
  permitted for the owner's credentials (diagnostics only), and that RDS accepts `pg_stat_statements.track_utility=0`.

## 11b. Record of the second live run (2026-12-04)
Facts from the local run directory (`report.txt`, `out-*.txt`, `DEADLINE.txt`) and the owner's report. I saw no AWS console, teardown output or bill.
- **Window:** created 15:00 to 15:06 local (07:00 to 07:06Z); deadline 13:00:08Z (21:00:08 +0800); the last stage output (`logs`) is from 15:13 local.
- **Passed:** creation; the network and privacy verifier (owner's report); `prep` (Docker, images, CA bundle with 114 certificates, private endpoint, `verify-full`
  login over TLS 1.3 to 16.16, **live plaintext refusal**); `step0` (migration role and database, `GRANT SET ON PARAMETER` accepted by RDS, migration account
  owns the database); `setup` (positive-control statement, migrate, 18 history rows all success, runtime and maintenance roles unprivileged, both log in over
  `verify-full`, second run a no-op, `migrate flyway`, operator `CREATED` then `NO_CHANGE`, cleanup `complete=true`); `tls` (B1 for three clients, B2, B3 for
  psql, Flyway, operator and cleanup with a wrong host and a wrong CA, B4); `logs` positive control (the canary is in the RDS log, 1 line); RDS log: 0 matches for
  all four passwords; container output: 0 matches for all four passwords, the synthetic subject and the admin email.
- **Finding (the only FAIL):** `pg_stat_statements` held one migration-password entry and one canary entry (`migrator,1`; `canary,1`; app and maintenance 0).
  Local reproduction (`tests/test-pgss-utility.sh`, disposable PostgreSQL 16, synthetic canaries): the source is a **top-level utility statement**, `CREATE ROLE ... PASSWORD`
  (and equally `ALTER ROLE ... PASSWORD`) sent while `pg_stat_statements.track_utility=on`; the provisioning shape (`set_config` SELECT plus a `DO` block with
  `EXECUTE format`) produces no entry, which matches the live app and maintenance counts of 0. That is step 0's statement, and the log canary's.
- **Explains the first run's failure:** on RDS `rds.force_ssl` is **not readable from SQL** (`current_setting` returns NULL; the old probe saw an error or nothing). Enforcement is
  proven by the live plaintext refusal (passed in `prep` and as B2); the parameter-group value is read by `30-verify-network.sh`.
- **Not run:** the optional `web` stage. Informational result: `hrpayroll_maint` can connect to the `postgres` database (PUBLIC keeps CONNECT; owner to review).
- **Teardown:** the owner reports it was run and verified. I did not see the teardown or `95-verify-gone.sh` output (none is stored in the run directory), so this
  is the owner's verification, not mine. The first run is **still unconfirmed by me**.
- **Spend:** unconfirmed; only the billing checks in section 10 confirm it.
- **Fix, verified locally only:** the parameter group now sets `pg_stat_statements.track_utility=off` at creation; step 0 begins with a guard that tries to set it for the
  session, **verifies it in that same session and stops with exit 3 before the password statement** if it is not off; `setup` refuses before any password SQL unless a
  fresh session reads `off`; the `logs` audit is described in section 6. **Still needing a live RDS run:** that RDS accepts the parameter name and value in the group
  (create stops if not), that a fresh session reads `off` (the guard cannot set it as the RDS master unless RDS permits it), that the `logs` audit returns `ok` with zero
  matches and `evictions=0`, and that the RDS log canary is still found with `log_statement=ddl`.

## 11a. Record of the first live run (2026-12-04)
Facts from the local run directory and the owner's report; I did not see the AWS console or any teardown output.
- **Window:** started 06:28:35Z (14:28 local), deadline 12:28:35Z; the last local files were written about 14:46 local, so the run lasted
  roughly 18 minutes.
- **Passed:** `10-create.sh` completed (every ID recorded; the created instance matched the 16.16 / db.t4g.micro / gp3 / 20 GiB / private pins, since the
  script stops otherwise and wrote `run.env`); the network and privacy verifier passed (owner's report; it needed the carriage-return
  normalization that is now in `30-verify-network.sh`); in `prep`: Docker ready, both images loaded, the RDS CA bundle downloaded (114
  certificates, sha256 prefix `90a6f1a7978a1b1b`), the endpoint resolved to a `10.77.x.x` address, and the master logged in with **verify-full
  over TLS** to PostgreSQL 16.16 (TLSv1.3).
- **Failed:** `prep` at the `rds.force_ssl` read (the old probe compared the value to fixed strings and discarded the error text, so the
  cause was not captured). `prep` ran at least twice. The probe is rewritten (section 6) and covered by offline tests; the cause is still
  **unknown until a live run**.
- **Never ran:** removal of the master-password object from the bucket (the driver stops on a failed stage, so it stayed in the bucket until the
  bucket was deleted); `step0` (migration role and database, the `GRANT SET ON PARAMETER` attempt); `setup` (positive-control statement, migrate, Flyway
  history, roles, second run, `migrate flyway`, operator, cleanup); `tls` (B1 to B4, including the live plaintext refusal as B2);
  `logs` (positive control, leak counts, `pg_stat_statements`); `web`; the switch of the parameter group from `none/panic` to `ddl/error`. So **no RDS-specific
  result for migrations, role provisioning, password-safe logging or plaintext refusal exists yet**.
- **Teardown:** the run directory holds no teardown or `95-verify-gone.sh` output, so I cannot tell whether teardown ran. **Deletion is not confirmed by me; treat the RDS instance, runner and VPC as possibly still running.** Run `bash ops/rds-rehearsal/95-verify-gone.sh <first run id, from your notes>`
  (read-only), and again after 24 hours.
- **Spend:** unconfirmed. At the plan's rates 18 minutes of RDS, runner and public IPv4 is a few cents, far under the USD 2 ceiling, but only the day-1
  and day-3 billing checks (section 10) confirm it.

## 11. What this does not prove, and open risks
- **Not executed against AWS (original text; superseded by the four live runs of 2026-12-04, plan section 9b).** The scripts passed `bash -n` and an offline simulation with a stand-in for the AWS CLI (it logged the calls and
  made none), which exercised: the deadline recorded before any create call (and a declined prompt leaving no create call), the deadline in
  the tags and in the runner's timer arithmetic (future, near and past clocks), a stage refusing after the deadline, and teardown after the
  deadline. `06-local-launch-guards.sh` was run for real, locally (Docker only, no AWS) against the existing local `migrate` image: 32 refusals,
  4 controls and the Compose checks passed. AWS CLI argument validity, IAM sufficiency, the runner's package installation, the image start on 1 GiB of memory
  (`RUNNER_TYPE=t3.small` is the fallback, about USD 0.08 more for six hours) and every RDS-specific behaviour are **unverified**.
- RDS specifics that may differ from the local container and are reported by the run, not assumed: whether the master can `GRANT
  migrator TO CURRENT_USER WITH SET TRUE` and create a database for it, whether RDS accepts `GRANT SET ON PARAMETER`, whether
  RDS applies `pg_stat_statements.track_utility=off` from the parameter group (section 11b lists what the next live run must show), and whether
  `hrpayroll_maint` can connect to other databases (it can on the `postgres` database; owner to review).
- The master password is copied to the private bucket for a few minutes so the runner can read it, then deleted; it is never printed.
- The local rehearsal's PostgreSQL pins 16.15 and the RDS run uses 16.16 (your orderability check); the application is not otherwise changed.
- Out of scope: public DNS, public certificates, ACM, a real provider, Secrets Manager, Multi-AZ, backups, a scheduler for `cleanup`.
