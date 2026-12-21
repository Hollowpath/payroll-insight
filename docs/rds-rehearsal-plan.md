# Disposable RDS rehearsal: plan for owner approval (historical plan; four live runs are recorded in section 9b)

> **Document type: historical plan with a result log (section 9b).** Current instructions: [rds-rehearsal-runbook.md](rds-rehearsal-runbook.md). Map: [hosted-and-aws-guide.md](hosted-and-aws-guide.md).
>
> **Status as of 2026-12-21.** The plan was approved and executed: four live runs on 2026-12-04, recorded in section 9b (the fourth passed; billing for them is pending). The revision 2 and 3 text below is the plan as approved; "nothing created" describes the plan when written.
>
> *Original status line, kept:* "planning only (revision 2). No AWS resource has been created, no AWS call was made, and none will be until the owner approves the spend, the scope and the credentials below."
 Synthetic data only, one private
RDS instance, one runner, torn down the same session. It closes the RDS items of `docs/hosted-runbook.md` ("Still to verify on real RDS")
and the database-TLS limit of `docs/hosted-containers.md`. Live RDS is the only goal: no real provider, public DNS, public certificate or
production secret.

Revision 2 adds: how the runner reaches Session Manager and S3 without NAT (section 2a), who triggers teardown and the fallbacks (7),
verification by resource ID (7), a plan for billing data that arrives later (8), a recalculated estimate (3) and the CLI permissions (9).

Revision 3: the pins are fixed (PostgreSQL **16.16**, `db.t4g.micro`, 20 GiB gp3, Singapore, from the owner's successful orderability check), the
USD 2 ceiling is **before credits**, and the commands are in `docs/rds-rehearsal-runbook.md` with scripts in `ops/rds-rehearsal/` (prepared for review, not
executed, when this revision was written; four live runs followed, section 9b). Where the runbook and this plan differ in detail, the runbook is newer: the parameter group starts at `log_statement=none` /
`log_min_error_statement=panic` for step 0 and is switched to `ddl` / `error` afterwards; the runner role also reads and writes the report prefix and
may read the database's log files; names carry a unique run id; the report is `report.txt`.

## 1. Approval requested
| Item | Proposal |
|---|---|
| Region | `ap-southeast-1` (Singapore), the region of the earlier Cognito spikes. All prices are for this region |
| Time box | target 3 hours, **hard stop 6 hours** after the first resource is created |
| Estimated spend, 6-hour run | **about USD 0.30** (USD 0.296 computed; table in section 3). A 7-hour run (one hour of overrun) is about USD 0.34 |
| Spend ceiling requested | **USD 2.00** in total, before credits. It also covers one forgotten day (about USD 1.18); a forgotten month would be about USD 35 |
| Who runs it | **the owner decides** between (a) the owner running the commands with their own sign-in, or (b) an agent running them under the scoped credentials of section 9. Teardown is triggered by the owner in both cases (section 7) |
| Credentials | section 9 lists every permission; nothing outside it is used. Every resource carries the tags `Project=hrp-rds-rehearsal`, `Owner=<owner>`, `ExpiresBy=<UTC time>` and every name starts `hrp-rds-rehearsal`. Pre-existing resources (for example the `ClaimFlow` Cognito pool) are never read, changed or listed in a delete |

Not assumed: Free Tier credits (the spike notes say the account has credits; the estimate ignores them). Not requested: NAT gateway, **VPC
interface endpoints**, Secrets Manager, a customer KMS key, Multi-AZ, a read replica, CloudWatch log export, Performance Insights,
Enhanced Monitoring, backups, a load balancer, Route 53, ACM, Cognito.

## 2. Exact resources (all in one new VPC, so teardown is one tree)
| # | Resource | Setting |
|---|---|---|
| 1 | VPC `hrp-rds-rehearsal-vpc` | `10.77.0.0/16`, DNS support and hostnames on |
| 2 | Internet gateway + public route table | `0.0.0.0/0` to the gateway; associated with the runner subnet only |
| 3 | Subnet `...-public-a` | `10.77.0.0/24`, AZ `ap-southeast-1a`, runner only; auto-assign public IPv4 **off** at subnet level (the runner's network interface requests it explicitly) |
| 4 | Subnets `...-private-a`, `...-private-b` | `10.77.10.0/24` (1a), `10.77.11.0/24` (1b): RDS requires two AZs. Private route table with the local route only: no internet gateway route, no NAT |
| 5 | Security group `...-runner` | **no inbound rule at all**. Outbound: TCP 443 to `0.0.0.0/0` (Session Manager, S3, package repositories, the RDS CA bundle) and TCP 5432 to the db group only. The default allow-all egress rule is removed. DNS uses the VPC resolver and needs no rule |
| 6 | Security group `...-db` | inbound TCP 5432 **from the runner group only**; no outbound rule needed beyond the default |
| 7 | DB subnet group `...-db-subnets` | the two private subnets |
| 8 | DB parameter group `...-pg16` (family `postgres16`) | `rds.force_ssl=1` (already the default for 15+; set explicitly so the test is of our setting), `log_statement=ddl`, `log_min_duration_statement=-1`. Dynamic, no reboot |
| 9 | **RDS instance** `hrp-rds-rehearsal-db` | PostgreSQL **16.16** (pinned from the owner's orderability check; the local images pin 16.15), class **db.t4g.micro** (confirm with `describe-orderable-db-instance-options`), **Single-AZ**, **gp3 20 GiB** (the minimum), encrypted with the default `aws/rds` key, **`--no-publicly-accessible`**, backup retention **0**, no final snapshot, no Performance Insights, no Enhanced Monitoring, no log export, no deletion protection (it must be deletable), CA = the region's default (`rds-ca-rsa2048-g1` per the AWS documentation; read back from the instance), master user `rehearsal_master`, master password generated locally and passed by `file://` so it is never on a command line |
| 10 | IAM role + instance profile `...-runner` | `AmazonSSMManagedInstanceCore`; read of the one S3 bucket; and the dead-man statement of 7.2 (`rds:DeleteDBInstance` on the one instance ARN). No SSH key |
| 11 | EC2 `hrp-rds-rehearsal-runner` | **t3.micro**, x86_64 Amazon Linux 2023 (latest SSM-parameter AMI), 8 GiB gp3 root, **public IPv4 (outbound only)**, runner group, instance profile, IMDSv2 required; shutdown behaviour **terminate**, `shutdown -h +300` armed, so the runner cannot outlive 5 hours |
| 12 | S3 bucket `hrp-rds-rehearsal-<random>` | private, all four public-access blocks on, holds the two image archives (about 1 GB) and the report; deleted at teardown |

Images (built locally from the current tree, `docker save`, verified `linux/amd64` first): `hrpayroll-hosted-migrate:local` (psql, Flyway,
provisioning scripts) and `hrpayroll-hosted-backend:local` (operator, cleanup, and the optional web start). The runner installs Docker and
`docker load`s them.

### 2a. How the runner reaches Session Manager and S3 without NAT
**Chosen: runner in the public subnet with a public IPv4 address, inbound closed.** The runner's SSM agent opens outbound HTTPS to the
regional Systems Manager endpoints (`ssm`, `ssmmessages`, `ec2messages`) through the internet gateway; the same path serves S3
(`s3.ap-southeast-1.amazonaws.com`), the Amazon Linux package repositories and the RDS CA bundle. There is no inbound path: the runner
group has no inbound rule, there is no SSH key or port 22, and a Session Manager session is an outbound connection the agent makes.
**RDS stays private:** it is in the two private subnets, whose route table has no internet route, `PubliclyAccessible=false`, no public IP is
ever attached to it, and its security group admits only the runner group on 5432. The runner is the only resource with a public IPv4
address, and that address is billed (USD 0.005 per hour, in the estimate).

**Verified before the first database step and again at the end** (names and flags only): the runner group's `IpPermissions` is empty; the
runner's only public address is the one on its own interface; the db group has exactly one inbound rule whose source is the runner group;
the private route table has no `0.0.0.0/0` route; the RDS instance reports `PubliclyAccessible=false`.

**Rejected: VPC interface endpoints for SSM** (private runner, no public IPv4). They need `ssm`, `ssmmessages` and `ec2messages` (three
endpoints; `ec2messages` may not be needed by the current agent, which is unconfirmed), at **USD 0.013 per endpoint-hour** plus USD 0.01 per
GB processed (VPC price file, `ap-southeast-1`), in one AZ about **USD 0.039 per hour, USD 0.23 for six hours**, against USD 0.03 for the
public IPv4 address. Package repositories and the CA bundle would also need a path (an S3 gateway endpoint is not billed hourly in the price
file; the bundle and Docker packages still come from non-S3 hosts). It costs about eight times more for a hardening the closed-inbound
design already provides. **Also rejected:** a NAT gateway (hourly and per-GB charges, more resources) and a public RDS.

## 3. Estimated spend (USD, on-demand, official AWS price list files for `ap-southeast-1`)
Sources: `https://pricing.us-east-1.amazonaws.com/offers/v1.0/aws/{AmazonRDS,AmazonEC2,AmazonVPC,AmazonS3}/current/ap-southeast-1/index.json`,
publication dates 2026-12-02 (RDS), 2026-12-03 (EC2), 2026-11-30 (VPC), 2026-11-29 (S3), read on 2026-12-04. Prices change; re-read them
at approval time.

| Line | Rate | 6 h (hard stop) | 24 h (forgotten) |
|---|---|---|---|
| RDS db.t4g.micro Single-AZ, PostgreSQL | 0.025 / h | 0.1500 | 0.6000 |
| RDS gp3 storage, 20 GiB (PostgreSQL, Single-AZ) | 0.138 / GB-month (730 h) | 0.0227 | 0.0907 |
| RDS backup storage | retention 0 | 0 | 0 |
| EC2 t3.micro Linux | 0.0132 / h | 0.0792 | 0.3168 |
| EBS gp3 root 8 GiB (the file lists 0.096 and 0.192 per GB-month; the higher is used) | 0.192 / GB-month | 0.0126 | 0.0504 |
| Public IPv4, in use (the runner only; RDS has none) | 0.005 / h | 0.0300 | 0.1200 |
| VPC interface endpoints, NAT gateway | not created | 0 | 0 |
| S3 Standard about 1 GB (6 h) and about 20 PUT requests | 0.025 / GB-month; 0.005 per 1,000 PUT | 0.001 | 0.001 |
| Data transfer | inbound and same-region S3 free; outbound well under 1 GB | 0 | 0 |
| **Total** | | **0.296, about 0.30** | **1.18** (30 days about 35) |

Assumptions: both compute resources run the full 6 hours (the larger case); billing is per second, with RDS charging at least 10
minutes, which the 6-hour case already exceeds; the public IPv4 address is held for the runner's whole life. **Margin:** the requested
USD 2.00 ceiling is about 6.8 times the 6-hour estimate. Not costed and not created: anything outside section 2. If a line proves wrong the
run stops.

## 4. Steps (not run)
**0. Read-only preparation (no resources):** confirm account and region; `describe-db-engine-versions`, `describe-orderable-db-instance-options`
(class and storage), `describe-certificates` (default CA); build and `docker save` the images; generate every secret locally (hex, never
printed); download `https://truststore.pki.rds.amazonaws.com/global/global-bundle.pem` and record its SHA-256.

**1. Create** resources 1 to 12 in order; **write each ID to `.local/rds-rehearsal/ids.json` the moment it is returned** (section 7.1); wait
for the instance `available`. The runner pulls the archives from S3, loads the images, places the CA bundle at `/dbca/ca.pem`.

**2. Database setup order, as in the runbook, against the endpoint** (`HOSTED_DB_HOST` = the instance's DNS name, `HOSTED_DB_CA_DIR` = the bundle):
- Step 0 by the master user: create `hrpayroll_migrator` (LOGIN, CREATEROLE, no superuser), the hosted database owned by it, and attempt
  `GRANT SET ON PARAMETER` for the four logging parameters. **Record whether RDS allows it** (runbook item 2). If it does not, the
  scripts must stop (fail closed): that is a pass for the safety property and a finding for the setup (options: connect as the
  `rds_superuser` master for steps 1 and 2, or fix the values in the parameter group; an owner decision, not made here).
- Step 1 `migrate`, step 2 `provision-maintenance`, operator `provision-admin` (synthetic subject), `cleanup`, all with the compose files'
  settings (`verify-full`, `DB_TLS_REQUIRED=true`).

**3. Teardown** (section 7) immediately after the checks, then verify nothing remains.

## 5. What is verified, and how (each result is a name, a flag or a count; no secret is recorded)
| Runbook item | Check | Pass |
|---|---|---|
| 1 Roles | as the migration account, then the master: `hrpayroll_app` and `hrpayroll_maint` created and altered; `rolsuper/rolcreaterole/rolcreatedb/rolreplication/rolbypassrls` all false for both; `hrpayroll_maint` login works on the hosted database and is **refused** on a second, unprovisioned database in the same instance | all true |
| 3 Migrations | default `migrate` ends `migrate: done`; `flyway_schema_history` has V1 to V18, all `success`; V2's `REVOKE ... ON DATABASE` and V3's `CREATE EXTENSION btree_gist` succeeded as the database owner; a second run is a no-op; `migrate flyway` alone also succeeds | V1 to V18 applied |
| Runtime | operator `provision-admin` returns `CREATED` then `NO_CHANGE` as `hrpayroll_app`; `cleanup` returns `complete=true` as `hrpayroll_maint`; optional: the backend started as `hrpayroll_app` with synthetic `https://idp.invalid` provider addresses reaches `/actuator/health` UP (expected not to contact the provider at startup; skip and record if it does) | results as stated |
| 2, 4 Password-safe logs | the parameter group has `log_statement=ddl`. (a) **Positive control:** as the master, `CREATE ROLE canary_probe LOGIN PASSWORD '<canary>'` (a throwaway synthetic value, never used elsewhere) then drop it; the RDS log file, fetched with `download-db-log-file-portion` (no CloudWatch export, no cost), **contains** the canary, proving the log would record a password. (b) After steps 1 and 2 and the operator and cleanup runs, a count on the runner (the log is piped to `grep -c` with the passwords in the environment, never printed) shows **0** occurrences of `APP_DB_PASSWORD`, `MAINT_DB_PASSWORD`, the migration password and the master password. (c) `pg_stat_statements` (loaded by default on RDS; create the extension in the `postgres` database) holds no row containing a password or canary from the provisioning statements. (d) the runner's own container output contains none of the secrets. The step-0 `CREATE ROLE ... PASSWORD` run by the master is **not** protected by the scripts: the plan runs it with `SET log_statement='none'` first, and records whether the master may |
| 5 TLS | the instance's CA read back; psql and Flyway and JDBC (operator, cleanup, web) connect with `verify-full` and the bundle, and `pg_stat_ssl` shows every session as TLS with its protocol version. **Refusals:** (i) the instance's private IP address as the host (the certificate carries the DNS name, not the address): hostname mismatch; (ii) the rehearsal's test CA instead of the RDS bundle: certificate verify failed; (iii) `sslmode=disable` against `rds.force_ssl=1`: rejected by RDS. `sslmode=prefer` is **not** expected to be refused by RDS when TLS is negotiated; weaker client modes are refused by the launch-path guards (`DB_TLS_REQUIRED`), proven offline by `06-local-launch-guards.sh` (revision 4); (iv) psql, Flyway, operator, cleanup and the web start each for (i) and (ii) | right settings connect, every wrong one is refused with a TLS verification error |
| 6 Private path | the checks listed in 2a (empty runner inbound, one db inbound rule from the runner group, no internet route on the private subnets, `PubliclyAccessible=false`); the endpoint resolves to a `10.77.x.x` address from the runner; the same endpoint from the owner's machine does not connect | all true |
| Reporting | one `report.json` of names, flags, counts, the engine minor, the CA identifier and the bundle SHA-256 | no secret, subject or password |

## 6. Stop conditions
Stop and tear down at once if: a command would create anything not in section 2; the estimate is exceeded by 2x at any point (check the
running time against the table); `rds.force_ssl` or `verify-full` cannot be demonstrated; any secret appears in a log or output (then
rotate nothing: the whole environment is disposable and is deleted); the 6-hour limit is reached.

## 7. Teardown: who triggers it, fallbacks, and verification by ID
**Trigger: the owner.** Teardown starts when (a) the checks are done and the owner says so, (b) any stop condition of section 6 occurs, or
(c) 6 hours after the first resource, whichever is first. An agent may run the commands only after the owner's go and only from the
manifest; it never decides to keep something. If the owner is unavailable, the hard limit in 7.2 acts without anyone.

### 7.1 The ID manifest (recorded as resources are created)
`.local/rds-rehearsal/ids.json` (git-ignored, no secrets) records, as each command returns: account ID, region, VPC, subnets, route
tables, internet gateway, security groups (`sg-`), DB subnet group, parameter group, **DB instance identifier `hrp-rds-rehearsal-db`
and its `DbiResourceId` (`db-...`)**, instance ARN, instance `i-`, volume `vol-`, network interface `eni-`, public address and
association ID, IAM role and profile names, bucket name, start time and `ExpiresBy`. The agent also **posts the DB identifier, the
instance ID and the region to the owner in the chat as soon as the RDS create call returns**, so the owner can act without the manifest. The
DB identifier is fixed in advance (`hrp-rds-rehearsal-db`), so even with nothing recorded the owner can delete the one expensive resource.

### 7.2 If the runner or the agent session fails
1. **Owner deletes RDS directly** (console or any shell with the owner's credentials, no runner, no agent):
   `aws rds delete-db-instance --region ap-southeast-1 --db-instance-identifier hrp-rds-rehearsal-db --skip-final-snapshot --delete-automated-backups`.
   RDS is the line that bills most (USD 0.025 plus storage per hour); the runner costs about USD 0.020 per hour including its address and disk.
2. **Dead-man timer (second line, not relied on):** the runner's instance role may call `rds:DeleteDBInstance` on the one instance ARN only,
   and a `systemd` timer armed at start (+5 h 30 min is too late for the +5 h shutdown, so it fires at **+4 h 45 min**) runs that delete; the
   +5 h shutdown-terminate then ends the runner. It works only while the runner is alive; if the runner has died, use step 1 and step 3.
3. **Owner terminates the runner and removes the rest** by ID from the manifest (or by tag `Project=hrp-rds-rehearsal` in the console's Tag
   Editor if the manifest is lost), in the order of 7.3.
4. **Optional, owner's choice, uncosted here:** an AWS Budgets alert at USD 1 on the account as a notification only. It does not delete
   anything and its pricing was not checked in this revision.

### 7.3 Teardown order (each step verified before the next)
1. `terminate-instances --instance-ids <i->`; wait `terminated`.
2. `delete-db-instance` (7.2.1); wait until `describe-db-instances` reports not found. Do this **first** if anything has gone wrong.
3. Delete the parameter group and the DB subnet group (after the instance is gone).
4. Empty and delete the S3 bucket (objects, then bucket).
5. Remove the role from the instance profile, delete the profile and the role (inline policies first).
6. Delete the two security groups (runner, then db), the subnets, the route tables, detach and delete the internet gateway, delete the VPC.
7. Delete the local private files (`.local/` secrets and run records; the public CA bundle may stay). Keep a copy of `ids.json` (IDs only) for 7.4 and section 8.

### 7.4 Verify deletion by resource ID (each line is run for every recorded ID; "gone" means the API's not-found error)
| Resource | Check by ID | Expected |
|---|---|---|
| RDS instance | `rds describe-db-instances --db-instance-identifier hrp-rds-rehearsal-db`; and `--query "DBInstances[?DbiResourceId=='<db-...>']"` over all instances | `DBInstanceNotFound`; empty |
| RDS leftovers | `rds describe-db-snapshots --db-instance-identifier hrp-rds-rehearsal-db`; `rds describe-db-instance-automated-backups --dbi-resource-id <db-...>` | empty (no snapshot, retention 0) |
| Parameter group, subnet group | `rds describe-db-parameter-groups --db-parameter-group-name ...`; `describe-db-subnet-groups --db-subnet-group-name ...` | not found |
| Runner | `ec2 describe-instances --instance-ids <i->` | `terminated` (stays listed for about an hour; a later call returns nothing) |
| Volume, interface, address | `describe-volumes --volume-ids <vol->`; `describe-network-interfaces --network-interface-ids <eni->`; `describe-addresses` for the public address (an automatic address has no allocation) | not found |
| Network | `describe-security-groups --group-ids`; `describe-subnets --subnet-ids`; `describe-route-tables --route-table-ids`; `describe-internet-gateways --internet-gateway-ids`; `describe-vpcs --vpc-ids` | each not found |
| IAM | `iam get-role --role-name ...`; `iam get-instance-profile --instance-profile-name ...` | `NoSuchEntity` |
| S3 | `s3api head-bucket --bucket ...` | 404 |
| Cross-check | tagging API `get-resources --tag-filters Key=Project,Values=hrp-rds-rehearsal` in the region (it can lag by minutes), and `cloudtrail lookup-events` for the `DeleteDBInstance` and `TerminateInstances` events of those IDs | no live resource; both events present |
Repeat the whole table **after 24 hours** (a stale cache or an eventually consistent listing can hide a resource), and record the result.

## 8. Billing data that arrives after teardown
Billing data lags the usage by up to about a day, and charges for the last hours, partial hours and rounding can appear later. A
verified teardown (7.4) is the proof that nothing is *running*; billing is the proof that nothing was *charged*. Plan:
1. **Record, at teardown:** the exact start and end times of each resource from the manifest and CloudTrail (the expected billed
   quantities: RDS instance-hours, EC2 hours, public IPv4 hours, about 20 PUT requests), and the 6-hour estimate (USD 0.296).
2. **T+1 day, T+3 days, and when the month closes:** the owner reads the Billing console (Bills and the Cost Explorer *screen*; not the
   Cost Explorer API, which charges per request, as the spike notes record). Filter by date range and by service (RDS, EC2 compute and EBS,
   VPC public IPv4, S3). **Tag filters will not work** unless the owner activated cost allocation tags beforehand; activation is not
   retroactive and takes up to a day, so the plan relies on date, service and usage type, not on tags.
3. **Compare quantities, not only dollars** (the account may have credits that show USD 0): RDS instance-hours at most about 6.5, EC2 at
   most about 6.5 hours, public IPv4 at most about 6.5 hours, no NAT, interface-endpoint or Elastic IP lines, no RDS backup or snapshot
   storage. Any other line item, or any quantity beyond the run window, is a finding: re-run the 7.4 sweep, then check CloudTrail for the
   creator.
4. **Decision rule:** observed total up to USD 2.00 is within the approval; above it the owner is told at once and decides.
5. Record the observed totals in a "Result" section of this document at each check. **Until the T+3 check the figure in this plan is an
   estimate, and after teardown the run is reported as "torn down and verified; spend unconfirmed" if the billing check has not yet run.**

## 9. CLI permissions needed (so the owner can choose credentials)
**Choice:** (a) the owner runs the steps with their own sign-in (no new credentials); or (b) a dedicated temporary IAM role for an agent,
session limited to 8 hours, region-locked to `ap-southeast-1` (`aws:RequestedRegion`), with the actions below, resource-scoped to the
`hrp-rds-rehearsal*` names and the tag `Project=hrp-rds-rehearsal` wherever the service supports it (the `Describe*` and `List*` actions
and `CreateVpc` and similar do not, so they are listed unrestricted, read-only or tag-on-create). This revision lists actions only; the
policy document is written after the owner chooses and is reviewed before use. Not granted in either case: other IAM entities, other
buckets, other RDS instances, Cognito, Organizations, billing, Cost Explorer, KMS administration.

| Service | Actions |
|---|---|
| STS | `GetCallerIdentity` |
| EC2: network | `CreateVpc`, `DeleteVpc`, `ModifyVpcAttribute`, `CreateSubnet`, `DeleteSubnet`, `CreateInternetGateway`, `AttachInternetGateway`, `DetachInternetGateway`, `DeleteInternetGateway`, `CreateRouteTable`, `CreateRoute`, `AssociateRouteTable`, `DisassociateRouteTable`, `DeleteRouteTable`, `CreateSecurityGroup`, `AuthorizeSecurityGroupIngress`, `AuthorizeSecurityGroupEgress`, `RevokeSecurityGroupEgress`, `RevokeSecurityGroupIngress`, `DeleteSecurityGroup`, `CreateTags` |
| EC2: runner | `RunInstances` (with the subnet, group, image, volume and profile resources it names), `TerminateInstances`, `ModifyInstanceAttribute`, `DescribeInstances`, `DescribeInstanceTypes`, `DescribeImages` |
| EC2: verify (read) | `DescribeVpcs`, `DescribeSubnets`, `DescribeRouteTables`, `DescribeInternetGateways`, `DescribeSecurityGroups`, `DescribeSecurityGroupRules`, `DescribeNetworkInterfaces`, `DescribeVolumes`, `DescribeAddresses`, `DescribeAvailabilityZones` |
| SSM | `GetParameter` on the public Amazon Linux AMI parameter; `DescribeInstanceInformation`, `SendCommand`, `GetCommandInvocation`, `ListCommandInvocations`, `StartSession`, `TerminateSession` (document and instance scoped to the runner) |
| RDS: create and delete | `CreateDBInstance`, `DeleteDBInstance`, `CreateDBSubnetGroup`, `DeleteDBSubnetGroup`, `CreateDBParameterGroup`, `ModifyDBParameterGroup`, `DeleteDBParameterGroup`, `AddTagsToResource` |
| RDS: read and log | `DescribeDBInstances`, `DescribeDBEngineVersions`, `DescribeOrderableDBInstanceOptions`, `DescribeCertificates`, `DescribeDBParameters`, `DescribeDBSubnetGroups`, `DescribeDBParameterGroups`, `DescribeDBSnapshots`, `DescribeDBInstanceAutomatedBackups`, `DescribeDBLogFiles`, `DownloadDBLogFilePortion`, `ListTagsForResource` |
| S3 (bucket only) | `CreateBucket`, `PutBucketPublicAccessBlock`, `PutBucketTagging`, `PutObject`, `GetObject`, `ListBucket`, `DeleteObject`, `DeleteBucket`; `s3:ListAllMyBuckets` for the prefix sweep |
| IAM (names `hrp-rds-rehearsal*` only) | `CreateRole`, `TagRole`, `AttachRolePolicy`, `DetachRolePolicy`, `PutRolePolicy`, `DeleteRolePolicy`, `CreateInstanceProfile`, `AddRoleToInstanceProfile`, `RemoveRoleFromInstanceProfile`, `DeleteInstanceProfile`, `DeleteRole`, `GetRole`, `GetInstanceProfile`, `ListRolePolicies`, `ListAttachedRolePolicies`, `PassRole` (to EC2 only, for the runner role). `CreateServiceLinkedRole` for `rds.amazonaws.com` only if the account does not already have it |
| KMS (default `aws/rds` key) | none to add: RDS encryption with the default key normally works for any principal the account's key policy allows; whether it needs `kms:CreateGrant`, `DescribeKey` or `Decrypt` for this role is **unconfirmed** and is found in step 0 or at the first create error |
| Tagging, audit (read) | `tag:GetResources`; `cloudtrail:LookupEvents` |
| Runner instance role (not the operator) | `AmazonSSMManagedInstanceCore`; `s3:GetObject` and `s3:ListBucket` on the one bucket; `rds:DeleteDBInstance`, `rds:DescribeDBInstances`, `rds:DescribeDBLogFiles` and `rds:DownloadDBLogFilePortion` on the one instance ARN; `s3:PutObject` on `reports/*` of the bucket |

The owner, not the agent, needs Billing console access for section 8; the agent needs none.

## 9b. Result log
- **2026-12-04, first live run:** creation, network privacy and a `verify-full` master login over TLS (16.16, TLSv1.3) passed; `prep` stopped at the
  `rds.force_ssl` read; migrations, role provisioning, password-safe logging, plaintext refusal and the optional web start **never ran**. Whether teardown ran is
  **unconfirmed** (no teardown output seen). **Spend unconfirmed** (estimate: a few cents; ceiling USD 2). Details and the fix: `docs/rds-rehearsal-runbook.md`, sections 6, 6b and 11a.

- **2026-12-04, second live run:** networking, migrations, role provisioning, operator, cleanup and all TLS checks passed; the RDS log and container output held
  no password (log canary found). One FAIL: `pg_stat_statements` held one migration-password entry, traced locally to step 0's `CREATE ROLE ... PASSWORD` under `track_utility=on`.
  Teardown reported verified by the owner (not seen by me); **spend unconfirmed**. Fix verified locally only; section 11b of the runbook lists what a third run must show.

- **2026-12-04, third live run:** the runner did not register with Session Manager in 15 minutes and the script stopped, after RDS had been created and the master password uploaded
  (old order). Nothing ran on the runner. **Root cause open** (no diagnostics were captured). Teardown reported verified by the owner (not seen by me); **spend unconfirmed**. `10-create.sh` now creates RDS and
  uploads a password only after the runner has registered and passed a harmless readiness command; see runbook sections 4 and 11c.

- **2026-12-04, fourth live run (passing):** migrations, role provisioning, verified TLS, plaintext rejection and zero password matches (RDS log, container output, `pg_stat_statements`) with the
  RDS log canary present. Teardown reported verified by the owner (not seen by me). **Billing pending.** Open decision: the maintenance role inherits `CONNECT` to the default `postgres` database
  (a deployment decision for the owner). The third run's root cause stays open. Details: runbook section 11d.

## 10. What stays out of scope
Public DNS, public certificates, ACM, a real provider or Cognito changes, production secrets or Secrets Manager, Multi-AZ, backups and
restore, a read replica, scheduling the cleanup, the proxy under a load balancer, any resource not listed in section 2, and any
change to the solo demo's disabled privileged-link replacement (`docs/hosted-runbook.md`).

**Stop for the owner's approval (as written; the approval was given and the runs happened, section 9b): nothing is created until the spend (USD 2.00 ceiling, 6-hour limit), the runner design (2a), who runs it
and under which credentials (9) are approved.**
