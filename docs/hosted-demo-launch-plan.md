# Hosted demo: launch plan for one synthetic demo (historical plan; the demo has since been launched)

> **Document type: historical plan, partly superseded.** For the current instructions use [hosted-demo-runbook.md](hosted-demo-runbook.md); for what happened, [deployment-verification-2026-12-20.md](deployment-verification-2026-12-20.md). Map: [hosted-and-aws-guide.md](hosted-and-aws-guide.md).
>
> **Status as of 2026-12-21.** The plan was executed: the scripts it describes were written, ran in five live runs and a full rehearsal on 2026-12-20, and the environment was torn down (verified). The AWS recheck (30 PASS, 0 FAIL) and an account-wide Cost Explorer review (net USD 0.00 after credits for 2026-12-20 to 2026-12-21) were done on 2026-12-21; the final invoice remains subject to AWS billing updates. Settings the plan called "proposed" (24 h lifetime, USD 3 ceiling) are the owner's decisions per run. Section 9, item 11 and section 10 carry dated notes.
>
> *Original status line, kept:* "proposal for owner approval. No AWS call was made and nothing was created or run to write this."
Synthetic data only. It builds on the merged hosted Compose stack (`docker-compose.hosted.yml`, `docs/hosted-containers.md`), the database setup order and logging rules
(`docs/hosted-runbook.md`) and the RDS rehearsal (`docs/rds-rehearsal-runbook.md`, whose fourth run passed; its billing is still pending). Where this plan reuses a rehearsal
script, that script is named; anything new is marked **to write** and is not claimed to exist.

## 1. Shape
One EC2 host runs the hosted Compose stack (proxy, frontend, backend; one-shots on demand) behind a public HTTPS name; a **private** RDS PostgreSQL 16.16 holds the data; Amazon Cognito is the
sign-in provider; the payslip PDFs live on a **separate EBS data volume** so they can be snapshotted with the database. Everything is in one new VPC, tagged `Project=hrp-demo`, `ExpiresBy=<UTC>`,
so teardown is one tree. No NAT, load balancer, ACM, Secrets Manager, CloudWatch export or Multi-AZ.

**Rejected:** an Application Load Balancer with ACM (a second TLS hop in front of the proxy, two public subnets, an hourly charge that was not priced here); NAT or interface endpoints (cost, and
the host already needs outbound 443 for Cognito); a public RDS.

## 2. Exact resources and settings
| # | Resource | Setting |
|---|---|---|
| 1 | VPC | `10.78.0.0/16`, DNS support and hostnames on |
| 2 | Subnets | public `10.78.0.0/24` (1a): the host; private `10.78.10.0/24` (1a) and `10.78.11.0/24` (1b): RDS only, route table with the local route only |
| 3 | Internet gateway, public route table | `0.0.0.0/0` to the gateway, public subnet only |
| 4 | Security group `host` | inbound **TCP 443** from the demo audience CIDR (owner choice, section 9; `0.0.0.0/0` if open); **TCP 80 only while the certificate is issued** (section 5), then revoked; **no SSH**. Outbound: 443 anywhere (Cognito, Let's Encrypt, image and package hosts, S3, SSM), 5432 to the `db` group |
| 5 | Security group `db` | inbound 5432 from the `host` group only |
| 6 | DB subnet group, DB parameter group `postgres16` | `rds.force_ssl=1`, `pg_stat_statements.track_utility=0`, `log_statement=none`, `log_min_error_statement=panic`, `log_min_duration_statement=-1` while any password is sent; then `ddl` / `error` (the rehearsal's sequence) |
| 7 | **RDS instance** | PostgreSQL **16.16**, `db.t4g.micro`, Single-AZ, gp3 20 GiB, encrypted (`aws/rds`), **`--no-publicly-accessible`**, backup retention **0** (manual snapshots only, section 7), no deletion protection, no Performance Insights, no log export, default CA (`rds-ca-rsa2048-g1`), master `rehearsal_master`-style user with a password passed by `file://` |
| 8 | IAM role and profile `host` | `AmazonSSMManagedInstanceCore`; read of the one S3 prefix. **No RDS, Cognito or EC2 rights**: an internet-facing host should not be able to delete its own database (see decision 6) |
| 9 | EC2 host | **t3.small** (2 GiB; **unverified**, see below), Amazon Linux 2023 x86_64, 10 GiB gp3 root, IMDSv2 required, profile, Elastic IP |
| 10 | EBS data volume | 5 GiB gp3, **encrypted**, mounted at `/srv/hrp/documents`, tagged for snapshots |
| 11 | Elastic IP | associated with the host (same hourly rate as an auto-assigned address, and it survives a stop/start so DNS and the certificate stay valid); released at teardown |
| 12 | S3 bucket `hrp-demo-<random>` | private, public-access blocks on; image archives (about 1 GB, three images), a short-lived `secrets/` prefix (section 6), `reports/` |
| 13 | DNS | one A record `DEMO_HOST` to the Elastic IP, TTL 60, in a zone the owner controls (decision 2) |
| 14 | Certificate | Let's Encrypt, `fullchain.pem` and `privkey.pem` in `HOSTED_TLS_DIR` on the host only |
| 15 | Cognito | one **Essentials** user pool (MFA off, admin-create-only, no email/phone attribute, invitations suppressed); one **confidential** app client (code flow, scope `openid`, 5-minute ID/access tokens, 60-minute refresh, revocation on, `prevent-user-existence-errors`); one prefix domain with managed login v2 and branding; a few synthetic users. The same settings as the spike (`smoke/cognito-aws.mjs`) |

**Unverified:** the backend, frontend, proxy and Docker on 2 GiB. The rehearsal's optional `web` stage was not run, and the earlier note keeps `t3.small` only as a fallback for the 1 GiB runner. Measure
memory in the first hour; the next size up is a one-line change.
**To write (nothing exists yet):** a Compose override mapping the `documents` volume to the data volume (a bind via `driver_opts`; `docker-compose.hosted.yml` itself stays unchanged), the three-image
build and save (the rehearsal's `05-build-images.sh` saves two; the frontend image is also needed, the pinned proxy image is pulled by digest on the host), and a launch variant of the rehearsal's
create and stage scripts.

## 3. Public HTTPS and Cognito URLs
Let `DEMO_HOST` be the chosen name (decision 2). All values come from `docs/hosted-runbook.md` ("Required settings") and the spike's configuration.

| Setting | Value |
|---|---|
| `APP_HOSTED_APP_ORIGIN` | `https://DEMO_HOST` (exact origin, no path, https) |
| `APP_HOSTED_REDIRECT_URI` | `https://DEMO_HOST/api/auth/hosted/callback`: **identical** to the app client's allowed callback URL |
| `APP_HOSTED_SIGNED_OUT_URI` | `https://DEMO_HOST/login`: **identical** to the app client's allowed sign-out URL (the app builds `logout?client_id=...&logout_uri=...`) |
| `APP_HOSTED_ISSUER` | `https://cognito-idp.ap-southeast-1.amazonaws.com/<pool id>` |
| `..._DISCOVERY_URI`, `..._JWKS_URI` | issuer + `/.well-known/openid-configuration`, issuer + `/.well-known/jwks.json` |
| `..._AUTHORIZE_ENDPOINT`, `..._TOKEN_ENDPOINT`, `..._REVOCATION_ENDPOINT`, `..._LOGOUT_ENDPOINT` | `https://<prefix>.auth.ap-southeast-1.amazoncognito.com` + `/oauth2/authorize`, `/oauth2/token`, `/oauth2/revoke`, `/logout` (revocation shares the token host, as required) |
| `HOSTED_PUBLISH` | `0.0.0.0:443` (host side only; Compose appends `:8443`, the proxy's port inside the container). Reachability is limited by the security group to the owner's IP |

Order of dependency: DNS name chosen, then Elastic IP and A record, then certificate, then the Cognito client (its URLs need only the name), then the application. The app refuses to start if the origin,
redirect or sign-out address disagree. Cognito requires https callbacks, so the certificate must be valid before the first sign-in.

## 4. Database TLS and utility-statement gate (both before any provisioning password)
1. **Hostname-verified TLS.** `HOSTED_DB_HOST` is the instance's DNS name (never the address); `HOSTED_DB_CA_DIR/ca.pem` is the RDS global bundle (record its SHA-256). The Compose file hard-codes
   `sslmode=verify-full` for every JDBC consumer and `PGSSLMODE=verify-full` with `DB_TLS_REQUIRED=true` for the psql scripts, and `rds.force_ssl=1` is in the parameter group. Before step 0 the
   launch script must show: a `verify-full` login works, a wrong host and a wrong CA are refused, and a plaintext attempt is refused (the rehearsal's `tls` stage and `check_plaintext_refused`, which passed live).
2. **Utility tracking off.** `pg_stat_statements.track_utility=0` in the group; then, in the privileged session that sends the step-0 password, `pgss_guard_sql` verifies `off` in that session and
   **exits 3 before the password statement** if not; and `setup` refuses before any password SQL unless a fresh session reads `off` (`ops/rds-rehearsal/probe-lib.sh`, `runner-checks.sh`, rehearsal run 4).
3. Provisioning order is unchanged: step 0 (master), step 1 `migrate`, step 2 `provision-maintenance`, operator `provision-admin`, then `up`.
4. Per the reorder after the third run, **no RDS instance and no password exist until the host has registered with Session Manager and passed the harmless readiness command** (`ready_gate`).

## 5. Certificate, secrets, and where each secret goes
**Certificate:** issued on the host with certbot (HTTP-01 needs port 80 open for a few minutes and the A record resolving; DNS-01 through the owner's DNS avoids port 80). The key is readable by uid 101
only (the proxy). No renewal is planned: a 24-hour life is far inside the 90-day validity. Files are deleted with the host. Let's Encrypt rate limits and the account/ACME terms are the owner's to accept.

**Secrets** are generated **on the host** with `openssl rand -hex`, `umask 077`, written once to per-service files under `/etc/hrp/` (root, mode 0600), never printed, never on a command line, and
never in S3, with these exceptions that must travel: the RDS **master** password (created locally, used by `create-db-instance --master-user-password file://`, copied to `secrets/` in the private bucket,
read by the host, deleted from the bucket after step 2) and the Cognito **client secret** (returned once by `create-user-pool-client` into a private local file, same path). The bucket prefix is deleted
before teardown ends.

| Service or command | Receives (variable names) | Created where | On the host afterwards |
|---|---|---|---|
| step 0 (privileged, once) | master credentials | local, via the bucket | deleted after step 2 |
| `migrate`, `provision-maintenance` | `HOSTED_MIGRATION_USER/PASSWORD`, `APP_DB_PASSWORD` / `MAINT_DB_PASSWORD`, `HOSTED_DB_*` | host | file shredded after step 2 |
| `operator` | `APP_DB_PASSWORD`, `APP_HOSTED_ISSUER`, `APP_HOSTED_OPERATOR_*` (the subject goes in the calling environment only) | host / owner | `APP_DB_PASSWORD` only |
| `backend` | `APP_DB_PASSWORD`, `APP_HOSTED_CLIENT_ID/SECRET`, `APP_HOSTED_PKCE_KEY`, `APP_HOSTED_CSRF_KEY` (different values, 32+ bytes), the endpoint and origin settings | host; client secret via the bucket | its own env file |
| `cleanup` | `MAINT_DB_PASSWORD` only | host | its own env file |
| `proxy` | certificate files only | certbot | `HOSTED_TLS_DIR` |

One env file per command, as `docs/hosted-containers.md` advises. Never run `docker compose config` or `docker inspect` where the output is kept: they print resolved values. The host is the trust boundary for
the demo (root can read every file); the compose file's per-service variable split protects the containers from one another, not the host from its administrator.

## 6. Backup and restore: database and payslip volume together
The two stores must come from **one quiesced moment**. Payslip rows reference files by checksum; a database newer than its files means missing PDFs, while files newer than the database are only
orphans (the janitor removes aged unreferenced files). The repository has no tool that reports a missing file for a row (none found in the scripts read); the verification step below is **to write**.

**Backup (stop-the-world, minutes):** pick `BACKUP_ID=bk-<UTC stamp>`. (1) `docker compose stop backend` (the worker is off by default); `sync`. (2) `aws rds create-db-snapshot` (identifier
containing `BACKUP_ID`, tag `BackupId`). (3) `aws ec2 create-snapshots` / `create-snapshot` of the data volume with the same tag. (4) Wait for both (`available`, `completed`). (5) Record `BACKUP_ID`, both
snapshot identifiers, the time, the file count and a sha-256 manifest of the volume. (6) `docker compose start backend`. A pair is valid only if both snapshots carry the same `BackupId`.

**Restore (into new resources; the original is never overwritten):** (1) `restore-db-instance-from-db-snapshot` with the same class, **private** placement, subnet group, `db` group, **the same parameter group
(it is not stored in the snapshot, so name it)**, encrypted. The roles and their passwords come back with the snapshot, so **no password-bearing provisioning runs again**. (2) The new endpoint is a new
name: set `HOSTED_DB_HOST` to it and confirm `verify-full` against it, a plaintext refusal and `track_utility=off` before any further SQL. (3) `create-volume --snapshot-id` (encrypted), attach, mount at
`/srv/hrp/documents`, verify the manifest. (4) `up -d --wait`, sign in, download one payslip and compare its checksum. (5) Delete what is no longer needed.

**Limits.** Retention 0 means no point-in-time recovery: the restore point is the last manual pair. A restore into a different AZ or instance is untested; **no restore drill has been run** (a drill is
about one extra `db.t4g.micro` hour, about USD 0.03 plus a volume, owner's choice). RDS manual snapshots inside the account's free backup allocation are not charged; a snapshot kept **after** the instance
is deleted is billed (USD 0.095 per GB-month for PostgreSQL, size about the used data, tens to hundreds of MB here).

## 7. Cost before credits for a fixed lifetime
Lifetime proposed: **24 hours** from the first create call, with the absolute deadline recorded before any create (as in the rehearsal), then torn down. Prices are the official AWS price-list files for
`ap-southeast-1`, read on 2026-12-04 (EC2 published 2026-12-03, RDS 2026-12-02, VPC 2026-11-30, S3 2026-11-29, Cognito 2026-11-19, Route 53 2026-11-18). Re-read them at approval time.

| Line | Rate | per hour | 8 h | **24 h** | 72 h |
|---|---|---|---|---|---|
| RDS `db.t4g.micro` Single-AZ, PostgreSQL | 0.025 / h | 0.0250 | 0.200 | **0.600** | 1.800 |
| RDS gp3 20 GiB | 0.138 / GB-month (730 h) | 0.0038 | 0.030 | **0.091** | 0.272 |
| EC2 `t3.small` Linux | 0.0264 / h | 0.0264 | 0.211 | **0.634** | 1.901 |
| Public IPv4 (the Elastic IP, in use) | 0.005 / h | 0.0050 | 0.040 | **0.120** | 0.360 |
| EBS gp3 15 GiB (10 root + 5 data) | 0.096 / GB-month | 0.0020 | 0.016 | **0.047** | 0.142 |
| **Hourly total** | | **0.0622** | **0.497** | **1.492** | **4.475** |
| S3 about 1 GB, a few dozen requests; EBS snapshot (about 1 GB used) held 24 h | 0.025 / GB-mo; 0.05 / GB-mo | | | ~0.003 | ~0.01 |
| RDS manual snapshot | within the free backup allocation while the instance exists | | | 0 | 0 |
| Cognito Essentials, a few users | 0.015 / MAU, after a 10,000-MAU free tier | | | 0 | 0 |
| Data transfer | inbound free; outbound is a few MB, inside the monthly free allowance | | | 0 | 0 |
| **Estimated total** | | | **about 0.50** | **about 1.50** | **about 4.49** |

Notes. (a) Optional DNS in Route 53: **USD 0.50 per hosted zone** (price file; count a full month) plus USD 0.40 per million queries; domain registration is not costed. (b) The free tiers (Cognito's 10,000
MAU is account-level and is not in the price file; it is as read on the pricing page on 2026-12-03 in `docs/hosted-cognito-spike.md`; the outbound-transfer allowance was not read from a file this time)
are not assumed to be credits. (c) A retained snapshot after teardown costs about USD 0.05 per month. (d) The EBS rate here is the single-AZ gp3 price (0.096); the rehearsal estimate used 0.192
conservatively. (e) Per-second billing; RDS has a 10-minute minimum, which the lifetime exceeds. (f) A **forgotten** demo costs about USD 1.49 per day, about USD 45 per month. **Requested ceiling:
USD 3.00 before credits** (about 48 hours at these rates). The billing checks of `docs/rds-rehearsal-runbook.md` section 10 apply, and the billing of the rehearsal and both Cognito spikes is still
unconfirmed.

## 8. Teardown
The owner triggers it (checks done, a stop condition, or the deadline). Idempotent, from recorded IDs and the deterministic names and tags, each step verified before the next (the rehearsal's
`90-teardown.sh` and `95-verify-gone.sh` are the pattern; the demo variants are **to write**):
1. Decide the backup (decision 5): keep or delete the manual RDS snapshot and the EBS snapshot, **before** the instance is deleted.
2. Remove `secrets/` from the bucket; stop the stack (`docker compose stop`); delete the A record.
3. Delete Cognito: domain, branding, app client, users, pool (the spike's reverse order), then verify by ID.
4. Terminate the host; wait; release the Elastic IP; delete the data volume (unless kept); delete the RDS instance (`--skip-final-snapshot --delete-automated-backups`, or a deliberate final snapshot) and wait for not-found.
5. Delete the parameter and subnet groups, empty and delete the bucket, detach and delete the role and profile, then security groups, subnets, route tables, the gateway and the VPC.
6. Delete local private files; verify by ID, again after 24 hours; then billing at 1 day, 3 days and month end.
There is no dead-man delete on the host (resource 8). The owner's calendar entry and, optionally, an AWS Budgets notification (not priced here) are the second line; the absolute deadline is in every tag.

## 9. Decisions and flags for the owner
1. **Approve** the shape, the 24-hour life and the USD 3.00 ceiling (or change them).
2. **Hostname and DNS:** a name you control (cost USD 0 at an outside registrar, USD 0.50 per month for a Route 53 zone) and HTTP-01 or DNS-01. The plan cannot proceed without a real name.
3. **Audience:** open 443 to the world, or only the viewers' CIDR (smaller exposure; Cognito's redirect happens in the viewer's browser, so a CIDR works).
4. **Instance size:** t3.small as planned, or measure first on t3.micro (unproven).
5. **Backups:** keep, after the demo, a snapshot pair (about USD 0.05 per month) or delete both; and whether to run one restore drill inside the demo window (about USD 0.03 plus a volume).
6. **No RDS rights on the host** (recommended) versus a dead-man delete like the rehearsal's (convenient, but a compromised public host could delete the database).
7. **Maintenance role and the default `postgres` database (explicit decision).** `hrpayroll_maint` inherits `CONNECT` on `postgres` because PostgreSQL grants it to `PUBLIC`; the rehearsal saw this on RDS
   (runs 2 and 4). It has no table privileges and the application database is separate, but whether the role may reach `postgres` at all is yours: **(a) accept** for a synthetic 24-hour demo and
   record it, or **(b) revoke** `CONNECT ON DATABASE postgres FROM PUBLIC` at step 0, which affects every role and was **not tested on RDS** (it would need a rehearsal run and a check that
   the application and cleanup still connect). Recommendation: (a) for this demo, (b) before any non-synthetic data. Other `PUBLIC` defaults on `postgres` (for example `TEMP`) were not examined.
8. **Privileged-link replacement stays disabled** (decision of 2026-12-04, `docs/hosted-runbook.md`). No replace, revoke or recovery command exists or will be added; a lost Admin or Officer sign-in is
   fixed by rebuilding the environment. Backup and restore do not change this.
9. **Cleanup is not scheduled:** rows become eligible 24 hours after expiry, so a 24-hour demo has none; run `cleanup` once by hand before teardown (expect zero rows), or decide otherwise.
10. **Payslip worker:** off by default; enable it only if the demo shows payslips (`HRPAYROLL_DOCUMENTS_WORKER_ENABLED=true`), and then the data volume matters.
11. **Not proven:** the host's memory, the whole stack against real Cognito and RDS together (the pieces were each rehearsed; the combination was not), a restore, and every item marked **to write**.
    > **Update 2026-12-21:** the 2026-12-20 rehearsal ran the whole stack against real Cognito and RDS on one small instance with two synthetic employees; that is one run, not a capacity test. A **restore remains untested** (a backup pair was created). The items marked **to write** now exist as `60-backup.sh`, `90-teardown.sh` and `95-verify-gone.sh`; see the runbook.

## 10. First commands (the scripts exist and have run against AWS; see the runbook ledger)
Inputs, DNS validation path, smoke checklist, restore checksum check and teardown: [hosted-demo-runbook.md](hosted-demo-runbook.md). Lifetime (24 h) and ceiling (USD 3) remain proposed settings.

```bash
bash ops/hosted-demo/tests/run-all.sh      # offline only
bash ops/hosted-demo/05-build-images.sh    # local build
# export DEMO_HOST, ALLOWED_HTTPS_CIDR, DEMO_DEADLINE_UTC, CERT_METHOD, COMPOSE_VERSION, COMPOSE_SHA256, EXPECTED_ACCOUNT_ID (runbook section 1)
bash ops/hosted-demo/10-launch.sh          # owner: first creating command; no RDS or password before the readiness gate
```
No domain? `CERT_METHOD=local-ca` uses a hosts-file name such as `hr-demo.test` and a name-constrained demo CA on your PC (runbook section 12; one /32 viewer).

Then, in order: `20-cognito.sh`, `30-certificate.sh`, `40-stages.sh <run> all`, `50-smoke.sh`, `60-backup.sh`, `90-teardown.sh`, `95-verify-gone.sh`.
