# Hosted demo runbook: owner-run launch, smoke test, backup, restore check, teardown

Synthetic data only. Scope and costs: [hosted-demo-launch-plan.md](hosted-demo-launch-plan.md). Every script lives in `ops/hosted-demo/`. **Status: the scripts passed offline checks
against a stand-in AWS CLI (section 11). None has run against AWS.** The owner runs every AWS-touching step; credentials stay in the owner's shell profile, never on a command line.

## 1. Inputs (all explicit; nothing is guessed)
| Input | Meaning | Refused when |
|---|---|---|
| `DEMO_HOST` | public name, e.g. `hr-demo.example.org` (you must be able to create its A record); **domain-free option:** a reserved name such as `hr-demo.test` (section 12) | not a DNS name, or an IP address; fails the app's origin or Cognito URL rules (section 12); a `.test`, `.example`, `.internal`, `.local` or `.localhost` name with a public method |
| `ALLOWED_HTTPS_CIDR` | the only source allowed to reach TCP 443, e.g. `203.0.113.7/32` | malformed; `0.0.0.0/0` unless `ALLOW_OPEN_HTTPS=yes`; for `local-ca` anything but a `/32` |
| `DEMO_DEADLINE_UTC` | absolute teardown deadline, `YYYY-MM-DDTHH:MM:SSZ` | under 1 h away, over `DEMO_MAX_LIFETIME_HOURS` (default **24**, proposed), or estimate over **USD 3** (proposed ceiling) |
| `CERT_METHOD` | `local-ca` (no domain, section 12), `dns01-file` (recommended with a domain and a restricted CIDR) or `http01` | missing; `local-ca` needs `CERT_DIR` and `LOCAL_CA_CERT`; `dns01-file` needs `CERT_DIR`; `http01` needs `ACME_EMAIL`, `CERTBOT_IMAGE`, `ALLOW_PORT80_WINDOW=yes` |
| `COMPOSE_VERSION`, `COMPOSE_SHA256` | Compose plugin pin; the host installs it only if the SHA-256 matches | missing |
| `EXPECTED_ACCOUNT_ID`, `AWS_REGION` | account guard and region | mismatch |

The lifetime and ceiling are **proposed settings** in `lib.sh` (`PROPOSED_LIFETIME_HOURS=24`, `CEILING_USD=3`), not decisions. Nothing is created until the banner (deadline, estimate, ceiling) is confirmed.
For `dns01-file`, the files in `CERT_DIR` are checked on your machine (names the host, key matches, expires after the deadline, not self-signed) before any AWS call.

## 2. Order of work
```bash
bash ops/hosted-demo/tests/run-all.sh          # offline, no AWS
bash ops/hosted-demo/05-build-images.sh        # local: migrate, backend, frontend archives
export DEMO_HOST=... ALLOWED_HTTPS_CIDR=... DEMO_DEADLINE_UTC=... CERT_METHOD=... EXPECTED_ACCOUNT_ID=... COMPOSE_VERSION=... COMPOSE_SHA256=...
bash ops/hosted-demo/10-launch.sh              # network, groups, bucket, IAM, volume, host, Elastic IP, readiness gate, then RDS; prints the DNS record to create
# create the A record DEMO_HOST -> printed Elastic IP (TTL 60)
bash ops/hosted-demo/20-cognito.sh <run>       # pool, client (callback/sign-out from DEMO_HOST), domain, one Admin user
bash ops/hosted-demo/30-certificate.sh <run>   # certificate installed; ingress re-verified
bash ops/hosted-demo/40-stages.sh <run> all    # prep (TLS gates) -> provision (utility gate, roles) -> up
bash ops/hosted-demo/50-smoke.sh <run>         # section 6
bash ops/hosted-demo/90-teardown.sh <run>      # by the deadline; then 95-verify-gone.sh <run>
```
No RDS instance or password exists until the host is registered with Session Manager and passes the readiness command (Docker, Compose, staged files). `40-stages.sh all` refuses to start unless the certificate and Cognito are in place, so no password is sent toward a run that cannot finish.

## 3. Hostname and certificate with restricted ingress (the DNS validation path; no domain: section 12)
Let's Encrypt validates from the public internet and publishes no fixed source range, so a host reachable only from `ALLOWED_HTTPS_CIDR` **cannot** pass HTTP-01 on 443.
- **`dns01-file` (recommended).** Obtain the certificate off the host with a DNS-01 challenge, then point `CERT_DIR` at the folder holding `fullchain.pem` and `privkey.pem`. Example, manual TXT record:
  `certbot certonly --manual --preferred-challenges dns -d "$DEMO_HOST"` (create the `_acme-challenge` TXT it prints, then copy the issued files out). Ingress never changes. The key transits the private bucket for minutes under `secrets/tls/`, is deleted, and `30-certificate.sh` verifies it is gone (a trap also deletes it on failure). The A record need not exist yet for issuance, only before people sign in.
- **`http01`.** Needs the A record resolving to the Elastic IP first (hard requirement, checked before anything opens). Port 80 is opened to 0.0.0.0/0 **only** for the issuance window, then revoked and verified; a trap revokes it on any failure. 443 stays restricted throughout. Use only if you accept those minutes.
Both paths finish by checking the final inbound rule set is exactly TCP 443 from the CIDR. The browser sees a verified certificate for `DEMO_HOST`; the Cognito callback is `https://DEMO_HOST/api/auth/hosted/callback`, sign-out `https://DEMO_HOST/login`.

## 4. Password and TLS gates (reused from the rehearsals)
Before any provisioning password: logging `none/panic`; `track_utility` off server-wide, then off inside the step-0 session; hostname-verified TLS (`verify-full`), plaintext refused, wrong CA refused, private IP as host refused. Afterwards: the pg_stat_statements audit, and password retention (only `/etc/hrp/stack.env` and `cleanup.env` remain, mode 600; migration and master credentials removed from `/run/hrp` and verified). The master and Cognito objects are removed from the bucket after the stage that uses them.

## 5. Decision to record: maintenance role access to the default `postgres` database
The maintenance role inherits `CONNECT` on the default `postgres` database (seen in the fourth rehearsal). Not changed here. Owner decides: accept for the solo synthetic demo, or revoke after provisioning.

## 6. Deployment smoke checklist
Automated by `50-smoke.sh` (curl only; no secrets): [ ] HTTPS verifies against the system store for `DEMO_HOST`; [ ] certificate names the host and outlasts the deadline; [ ] port 80 closed; [ ] sign-in redirect uses PKCE and the exact callback; [ ] anonymous `/api/auth/me` returns 401.
By hand: [ ] sign in as the Admin user from inside the CIDR; [ ] Admin screen loads; [ ] open a synthetic payslip PDF (if any exist); [ ] log out; [ ] from **outside** the CIDR the connection times out; [ ] take a backup pair (section 7); [ ] `95-verify-gone.sh` after teardown shows no FAIL.

## 7. Backup pair
`bash ops/hosted-demo/60-backup.sh <run>`: quiesce the backend, RDS snapshot, EBS snapshot of the payslip volume (same `BackupId` tag on both), wait, resume (also on failure). A pair is valid only if both carry the same `BackupId`. Restore into new resources as in the launch plan section 6. `90-teardown.sh` deletes the run's snapshots unless `--keep-snapshots` (kept snapshots are billed after the instance is gone).

## 8. Verify a restored payslip file against its database checksum
Stage `verify-payslips` (run on the host, as `hrpayroll_app`, over verified TLS): `bash ops/hosted-demo/40-stages.sh <run> verify-payslips`. It reads `storage_key`, `checksum`, `size_bytes` of every `payslip_document` row with `status = 'READY'` (`ROWS_SQL` in `payslip-lib.sh`) and compares each with the file under `/srv/hrp/documents/<storage_key>`. Output is counts only, never names or contents:
`payslips: ready_rows= ok= missing= size_mismatch= checksum_mismatch= malformed_rows= orphan_files=`
- **missing**: row without file (database newer than the volume: the dangerous case). **size_mismatch / checksum_mismatch**: file differs from the stored SHA-256. **malformed_rows**: unusable key or checksum. Any of these fails the stage.
- **orphan_files**: files with no READY row (volume newer than the database); informational, not a failure.
Pass means `ok = ready_rows` and the other failure counts are 0. One-file spot check by hand on the host: `sha256sum /srv/hrp/documents/<storage_key>` must equal the row's `checksum`; the app also recomputes it on download. Unverified: whether `hrpayroll_app` may read `payslip_document` as assumed (first real run answers it).

## 9. Teardown and billing
`90-teardown.sh <run> [--yes] [--keep-snapshots]` is idempotent and falls back to tags. Order: snapshots, RDS delete request, Cognito (domain, branding, client, user, pool), host, Elastic IP, data volume, wait for RDS, groups, bucket, IAM, network, local secrets. Delete the DNS record yourself. Then `95-verify-gone.sh <run>`. **Billing is unverified**: check Cost Explorer a day later; the estimate is about USD 1.50 for 24 h.

## 10. Failure behaviour
Any failure before RDS stops with no database and no password; teardown works on the partial run (tested offline). The host terminates itself 15 minutes after the absolute deadline; there is no RDS delete from the host, so **RDS still needs your teardown**.

## 11. What ran and what did not (domain-free option: section 12)
Ran offline: `bash ops/hosted-demo/tests/run-all.sh` (syntax; input, certificate and payslip checks with real openssl certificates; launch, partial-failure, certificate, Cognito, stage-gate, backup and teardown scenarios against `tests/fake-aws.sh`; the rehearsal create-order suite after the shared-library edits).
**Unverified:** every script against real AWS; the host stages (`host-stages.sh`) were only syntax- and order-checked; Compose on Amazon Linux 2023 and the pin download; certbot and Let's Encrypt; memory on t3.small; Docker Hub pulls; live Cognito behaviour; the payslip checks against a real restore; billing.

## 12. Domain-free option: `CERT_METHOD=local-ca` (hosts-file name, demo CA on your PC)
For one viewer, with no domain. Nothing is registered or created in DNS. The name is mapped in your Windows hosts file, and the certificate comes from a throw-away CA that lives on your PC.

**Why it is safe enough.** The CA is name-constrained to the one host (`nameConstraints permitted;DNS:<host>`; a test shows a certificate it signs for another name does not verify), valid 14 days, created by `local-ca.sh init`, and trusted only in **your Windows user** store. Its private key stays in `<dir>/ca/ca.key` on your PC, outside the repository. Only `leaf/fullchain.pem` (the leaf alone) and `leaf/privkey.pem` (the server's own key) and the **public** `ca.pem` are uploaded. `local_ca_check` refuses a leaf directory with any other file, a `fullchain.pem` that carries the CA, a second key, a `ca.pem` that contains a key, an unconstrained CA, a CA that expires before the deadline, or a leaf that does not verify as a server certificate for the host.

**Choose the name.** Use a reserved name: `hr-demo.test`, `*.example` or `*.internal`. Never `.local` (mDNS) or `.localhost` (browsers treat it as loopback). Before any AWS call `10-launch.sh` (and `local-ca.sh`) check the name against the app's hosted-origin rules and Cognito's URL rules, all built from one function (`origin_urls`): origin `https://<host>` (no port, credentials, fragment or trailing slash; the app's `STRICT` policy refuses anything else); redirect URI exactly origin + `/api/auth/hosted/callback`; sign-out URL `https://<host>/login` on the origin; each URL absolute `https`, at most 1024 characters, no wildcard or fragment (Cognito). `tests/test-local-ca.sh` also compiles the repository's own `HostedEndpointPolicy` and runs the three URLs through it, and fails if the callback path or the app's equality rules drift. The origin is recorded once (`URL_ORIGIN`); Cognito, the stack's `APP_HOSTED_*` settings and the smoke test all use it.

**Steps.**
```bash
export DEMO_HOST=hr-demo.test DEMO_DEADLINE_UTC=<same deadline as the launch>
bash ops/hosted-demo/local-ca.sh init  "$HOME/hrp-demo-ca"    # CA key stays here; outside the repo is enforced
bash ops/hosted-demo/local-ca.sh issue "$HOME/hrp-demo-ca"    # leaf valid past the deadline; self-verified
export CERT_METHOD=local-ca CERT_DIR="$HOME/hrp-demo-ca/leaf" LOCAL_CA_CERT="$HOME/hrp-demo-ca/ca/ca.pem" ALLOWED_HTTPS_CIDR=<your public IPv4>/32
bash ops/hosted-demo/10-launch.sh                                # prints the Elastic IP and the hosts line instead of a DNS record
bash ops/hosted-demo/local-ca.sh commands "$HOME/hrp-demo-ca" <run id>   # prints (does not run) the Windows commands below
```
then `20-cognito.sh`, `30-certificate.sh` (no ingress change, no DNS wait), `40-stages.sh <run> all`, `50-smoke.sh <run>` as in section 2. Ingress is exactly TCP 443 from your `/32`; your public address must not change during the demo (a change locks you out; fix it by tearing down or editing the rule yourself).

**Add the hosts mapping** (Administrator PowerShell; the Elastic IP is new for every run, so redo this for each launch):
```powershell
$h = "$env:SystemRoot\System32\drivers\etc\hosts"
Add-Content -Path $h -Value "<ELASTIC_IP> hr-demo.test # hrp-demo" -Encoding Ascii
ipconfig /flushdns
[System.Net.Dns]::GetHostAddresses("hr-demo.test")     # must print the Elastic IP
```
**Add the CA trust** (your user only, no administrator; Windows asks you to confirm): `certutil -user -addstore Root "<path>\ca.pem"`. Check: `certutil -user -store Root <SHA-1 thumbprint printed by local-ca.sh commands>`. Edge and Chrome use this store; Firefox has its own (Settings, Privacy & Security, Certificates, View Certificates, Authorities).

**Remove both after teardown** (this is also what `90-teardown.sh` reminds you of):
```powershell
$h = "$env:SystemRoot\System32\drivers\etc\hosts"    # Administrator PowerShell
(Get-Content $h) | Where-Object { $_ -notmatch '# hrp-demo$' } | Set-Content -Path $h -Encoding Ascii
ipconfig /flushdns
certutil -user -delstore Root <thumbprint>
certutil -user -store Root <thumbprint>                # must report not found
```
Then `bash ops/hosted-demo/local-ca.sh wipe "$HOME/hrp-demo-ca" --yes` deletes the CA key. The scripts never edit your hosts file or trust store.

**Smoke test with normal verification (required).** `50-smoke.sh` in this mode (1) checks the name reaches the Elastic IP, (2) runs curl against the **public** demo CA certificate with the host name still verified and never `-k`, and (3) runs `ops/hosted-demo/windows/smoke-system-trust.ps1`, which uses the **Windows certificate store and hosts file** (like the browser) with nothing bypassed. If that check does not pass, or PowerShell is not available, the smoke test **fails**; curl alone is not accepted. Then, by hand, open `https://hr-demo.test/` in Edge or Chrome: it must load with **no certificate warning and no click-through**, and then sign in (section 6). The host's own HTTPS check (`up` stage) verifies against the uploaded public CA certificate, never `-k`.

**Still needs a live Cognito check (nothing here proves it; no AWS resource was created):**
1. `create-user-pool-client` accepts `https://hr-demo.test/api/auth/hosted/callback` and `https://hr-demo.test/login` (a non-public TLD is expected to be accepted for `https`; only the live call shows it).
2. After managed-login sign-in, Cognito redirects the browser back to that exact callback, the browser resolves it through the hosts file, and the app completes the sign-in (code exchange from the host is unaffected by your name).
3. The sign-out redirect to `https://hr-demo.test/login` is accepted and lands on the app.
4. The app starts with these `APP_HOSTED_*` values (`HostedRuntimeSettings.from` needs a Spring environment; offline only its address policy was run).
5. Browser behaviour on first load: no warning through the Windows store, session cookies set on the `.test` name, Firefox if you use it.
6. `smoke-system-trust.ps1` was only parsed offline; the `certutil` and hosts commands were never run. Revocation handling of a private-CA leaf with no CRL/OCSP in Schannel is expected to pass and is unverified.

## 13. First live run: record and fixes (no identifiers; billing pending)
**Passed live:** RDS setup, migrations, Admin provisioning, cleanup. **Failed, so the app never started:** the `provision` stage's two fail-closed checks. **AWS teardown: verified by the owner after the run (`95-verify-gone.sh`).** **Billing: pending** (check Cost Explorer a day later; estimate about USD 1.50 for 24 h).

| Failure (as reported) | Exact cause | Fix |
|---|---|---|
| password scan read "4 of 5" probe values | `pgss_audit` (shared `probe-lib.sh`) probes five files: app, maint, migrator, master and `/sec/canary`. The rehearsal creates the canary; the hosted `provision` stage never did, so the fifth value was empty. The audit refused, as designed (an empty value would match every statement). | `provision` now writes a random `CANARY-` value, sends it once through the same guarded session as step 0 (a throwaway role, dropped at once) and scans container output for it. The audit also names unreadable probes by fixed label (`unreadable: canary`), never a value. |
| retention found one file left in `/run/hrp` | The count covers `sec/*` and every `*.env`; the removal list did not include `run.env`, the ids-and-names file every stage downloads into `/run/hrp`. Not a secret, but it matched the glob. | Removed with the rest (every stage downloads it again), together with `db_ip`, `step0.epoch` and `out/*`. The check still counts everything left, now by place and without names: `sec= env= out= other=`. A file nobody listed still fails the stage. |

**Also kept and tested:** the Cognito tag-map fix (`--user-pool-tags Project=...,RunId=...`, one shorthand argument). The AWS CLI stand-in now rejects a second space-separated tag token ("Unknown options") and a map without `=`, and the launch suite asserts the exact argument; with the old line restored the suite fails.
**Local checks:** `tests/test-provision-local.sh` runs the real `stage_provision` and `probe-lib.sh` against a disposable PostgreSQL 16 with `pg_stat_statements` (stand-ins only for psql transport, the four app containers and `aws`). Against the code as it was, it reproduces both messages exactly ("only 4 of 5 secrets were readable", "1 file(s) remain"); against the fix it passes, and it keeps these fail-closed: missing probe value, unlisted file, a password in container output, `track_utility` on. No secret value or statement text appears in any output.

## 14. Second live run: `pg_stat_statements INCONCLUSIVE (evicted)`, `evictions=?` (no identifiers; billing pending)
**Passed live:** the canary and temporary-file checks from section 13. **Stopped at:** the `pg_stat_statements` audit, so app startup never ran. **AWS teardown: verified by the owner. Billing: pending.** The startup gate stays fail-closed.

**Root cause, from the code (not from the live log).** The old audit treated a counter it could not read as a counter that had moved: `${dealloc:-1}` made an empty eviction counter into `1`, and `1 != 0` reported `evicted`. The report line prints `evictions=${dealloc:-?}`, and `?` appears only when that value is empty. So the counter was **not read and then lost in reporting; it was never read** (an unreadable or absent value). A genuine eviction would have printed a number.
**What the live log cannot establish:** *why* it was empty. The audit ran psql without `ON_ERROR_STOP`, so a failing `pg_stat_statements_info` query (missing view, privilege, version) exits 0 and its error text was discarded; an absent row, a NULL and a parse miss all look the same. Which of those happened is **unknown**.
**Related gaps closed in the same code:** an empty or non-numeric statistics-reset time was skipped silently (it could pass), and a non-numeric entry count passed the "entries exist" test.

**Fix (`probe-lib.sh`, `host-stages.sh`).**
- `pgss_snapshot` reads the eviction counter (`dealloc`) and the statistics-reset time **before any password SQL** and holds them in memory (no file, so retention is unchanged). `pgss_audit` reads them again afterwards. Every counter is validated: a number, or the fixed word `missing` or `malformed` (a reset time may also be `none`). A raw value is never echoed.
- The audit now stops on any SQL error (`ON_ERROR_STOP`), reports `query-failed` with the first line of the error only (no statement text), and has a new verdict `no-counter` for any counter that is missing or malformed, before or after. Verdicts: `leak | not-off | no-counter | reset | evicted | no-data | no-secrets | query-failed | ok`.
- **Eviction** now means the counter grew past the baseline (`before=N after=M`). **Reset** means the reset time moved or the counter went backwards. With no baseline the old rule applies (the counter must be `0`). A reset is never performed and never establishes a pass; no script calls `pg_stat_statements_reset`.
- Report line, every verdict: `track_utility=off, entries=N, evictions: before=B after=A, stats_reset: before=T0 after=T1`.

**Secrets in error text.** The hosted `provision` stage did not register its secret files with `probe-lib.sh`, so an SQL error whose first line contained a secret would not have been withheld. It now sets `PROBE_SECRET_FILES` for everything in `/run/hrp/sec`; such a line is replaced by `(message withheld: it contains a secret)`. Only the first line is ever kept, so later lines that quote statement text never reach the report.

**What the next run will tell you.** On `no-counter`: whether the baseline or the audit read failed and which word (`missing` or `malformed`) each counter shows. On `query-failed`: the first line of the SQL error, which says whether the view, the privilege or the version is the cause. On `evicted`: the real before and after counts. On `reset`: both timestamps.

**Verified locally on PostgreSQL 16 (Docker, `postgres:16-alpine`).** `test-pgss-utility.sh`: 47 passed. `test-provision-local.sh`: 28 passed, including the real stage with an injected absent counter, a failed baseline read, an SQL error carrying a secret in its first line, a genuine eviction (`pg_stat_statements.max=100`) and a real reset; each leaves the report with an INCONCLUSIVE FAIL, no audit PASS, `FAILED=1` (so `40-stages.sh` stops before `up`), and no secret or statement text.
**Not verified on RDS:** that `pg_stat_statements_info` is readable by the master user there, the real reason the counter was empty in the second run, how RDS behaves under real eviction pressure, and the live parameter-group values. The next live run is the first evidence.

**Local checks.** `bash ops/rds-rehearsal/tests/test-pgss-counters.sh` (canned query function, no Docker): clean pass, absent/empty/malformed counters, baseline unreadable, growth versus a stable nonzero counter, counter going backwards, reset-time changes, no-baseline fallback, SQL error without statement text. `test-pgss-utility.sh` section 6b adds real PostgreSQL cases (genuine eviction with `max=100`, a real reset, a clean pass with a baseline); they skip when Docker or the image is absent.

**Not verified:** the fix on a real host (the next live run), the real migrate, operator and cleanup containers (stood in locally), and billing.

## 15. Third live run: `relation "pg_stat_statements_info" does not exist` (no identifiers; billing pending)
**Stopped at:** the `pg_stat_statements` audit (the second-run diagnostics from section 14 now named the error), so app startup never ran. **AWS teardown: verified by the owner after the run. Billing: pending** (check Cost Explorer a day later).

**Root cause, from comparing the passing RDS rehearsal with the hosted demo.** Same connection in both: the master user, database `postgres`, `verify-full`, the same `pgss_audit`. The difference is one step. The rehearsal's `stage_logs` runs `CREATE EXTENSION IF NOT EXISTS pg_stat_statements` as the master in `postgres` before it audits. The hosted `provision` stage never created the extension anywhere (the local test only passed because its harness pre-created it). The parameter group preloads the library, but the extension, and with it `pg_stat_statements` and `pg_stat_statements_info`, exists per database only after `CREATE EXTENSION`. So the view was absent, not hidden by a schema or a database difference.

**Fix.** `provision` now runs `pgss_ensure_views` (in `probe-lib.sh`) right after the logging gate and before the `track_utility` gate, the baseline read, secret generation and every password-bearing statement: `CREATE EXTENSION IF NOT EXISTS pg_stat_statements` as the master (the rehearsal's proven path), then a real read of both views. Verdicts: `ready`, `setup-failed` (first sanitized error line only), `unreadable` (fixed words per view). Anything but `ready` fails the stage and finishes before any password exists. The baseline read is now also done before any password and a failed read stops the stage there. The audit is unchanged and still fail-closed: with either view absent it returns `query-failed`.

**Verified locally on PostgreSQL 16 (Docker, `postgres:16-alpine`).** `test-pgss-utility.sh`: 69 passed (new section 6c starts with the extension absent: audit and baseline refuse; setup creates it, is idempotent, then password SQL and the audit pass; an unprivileged role and a server without the preload both stop before any password SQL, and no role is created). `test-provision-local.sh`: 34 passed (new section 4: real `stage_provision` with the extension absent runs clean with the setup line before the baseline and step 0; with no preload and no extension it stops with `setup-failed`, no `mig_pw` file and no step 0). `test-pgss-counters.sh`: 31 passed.
**Not verified on RDS:** that the master can `CREATE EXTENSION pg_stat_statements` in `postgres` on the hosted instance (the rehearsal did exactly this, so it is expected), and that the preload is present in the hosted parameter group's engine default. If either fails, the next run now stops at `pg_stat_statements setup (...)` before any password is sent, with the error's first line.

## 16. Fourth live run: readiness stopped at the RDS trust-store HTTPS check (no identifiers; billing pending)
**Passed live:** Session Manager, Docker, Compose, staged artifact access. **Stopped at:** `outbound HTTPS to the RDS trust store host failed`, before RDS existed (no database, subnet group, parameter group or password). **AWS teardown: verified by the owner after the run. Billing: pending** (check Cost Explorer a day later).

**Cause: still unknown.** The old check was one `curl -fsSI --max-time 20` with all output discarded, so the log cannot say whether it was DNS, a timeout, a connection or TLS fault, or an HTTP status. Nothing in the run distinguishes a transient fault from a persistent one (for example a missing outbound route or DNS on the host). Do not assume either.

**Changes (all offline-tested, no AWS call).**
- `runner-ready.sh`: up to 3 attempts, 5 s apart (`READY_HTTPS_TRIES`, `READY_HTTPS_PAUSE`; at most about 70 s). Each attempt prints one line: `trust store HTTPS attempt N of 3: curl exit E, category C, HTTP S`. Categories: `dns` (exit 5, 6), `timeout` (28), `connect` (7), `tls` (35, 51, 53, 54, 58, 59, 60, 64, 66, 77, 80, 82, 83, 90, 91), `reset` (52, 55, 56), `http` (22), `other`. curl's own error text, the host name and any address are never printed. A category is a fact about that attempt, not a proven cause.
- Retried: `dns`, `timeout`, `connect`, `reset`, `other`, and HTTP 429 or 5xx. Not retried: `tls` and other 4xx (waiting will not change them). **Fail-closed:** if no attempt succeeds the check emits `FAIL ... failed after N attempt(s) (last: curl exit E, category C, HTTP S ...)`, `run_ready_check` returns 1 and `ready_gate` stops before RDS. A recovery prints `recovered on attempt N` and still PASSes.
- `ready-lib.sh` printed `bash ops/rds-rehearsal/90-teardown.sh` for every caller, hosted runs included. It now prints `$READY_TEARDOWN_CMD`; `ops/hosted-demo/lib.sh` sets it to `bash ops/hosted-demo/90-teardown.sh`, and the rehearsal keeps its own path as the default. The failure message also points at the FAIL and INFO lines above it.

**What the next run will tell you.** The exit code and category of each attempt: `dns` or `connect` points at host networking (resolver, route, security-group egress 443), `timeout` at egress or a slow path, `tls` at a trust-store or interception problem, `http` with a status at the trust-store service itself. If all three attempts show the same category, treat it as persistent.

**Verified offline (`bash ops/rds-rehearsal/tests/test-ready-https.sh`, 43 passed):** the real `runner-ready.sh` and the real `ready_gate` against curl, docker and aws shims. Transient timeout/DNS/503/429 that recovers passes; a persistent failure exits 1 after exactly 3 attempts; TLS and 404 are not retried but fail; no curl text, host or address in the output; a persistent failure stops the gate before any RDS call and prints the hosted teardown path for a hosted run and the rehearsal's for the rehearsal. **Not verified:** any real network behaviour, and what the live failure actually was.

## 17. Fifth live run: Admin sign-in and HTTPS reached; two host fixes made permanent (no identifiers)
**Confirmed live (as reported by the owner):** the Cognito **Admin sign-in worked**; the **Windows HTTPS probe passed** (normal certificate and host-name verification); **AWS teardown was verified** by the owner after the run.
**Not confirmed:** **sign-out** (the Cognito logout and return to the sign-in page were not checked or reported) and **billing** (pending: check Cost Explorer a day later). Neither is claimed here.

**Separate finding: the Git Bash curl failure.** From Git Bash, `curl` against the demo URL failed while the Windows probe passed. **The live error text was not captured in the record I have, so the live cause is not established.** One candidate reproduces locally: Git for Windows' curl here is built on **Schannel**, which checks revocation, and a certificate from the private demo CA carries no CRL or OCSP address. With a synthetic CA and leaf, `curl --cacert ca.pem https://...` ended `curl: (60) schannel: the revocation status is unknown` (exit 60), the same chain verified OK with OpenSSL, a wrong host name still failed (`CertGetNameString() failed to match`), and adding `--ssl-revoke-best-effort` (chain, trust and host name still verified, only an unavailable revocation lookup tolerated) returned 200. This shows the failure is *possible* and what it looks like; it does not show it was the live one. **No script was changed for it:** `-k` and `--ssl-no-revoke` are not used, and `50-smoke.sh` still verifies normally. If you want curl smoke checks to pass from Git Bash with the demo CA, `--ssl-revoke-best-effort` is the narrowest option; that is a policy choice for the owner. Next time, record the first line of curl's error and `curl --version`.

**Two proven host fixes, now permanent (`host-stages.sh`).**
- `HOSTED_PUBLISH=0.0.0.0:443`. `docker-compose.hosted.yml` writes `"${HOSTED_PUBLISH}:8443"`, so the value is the **host side only**; the old `443:8443` resolved to the invalid `443:8443:8443`. The docs (`hosted-containers.md`, the launch plan) said `443:8443`; corrected. Binding `0.0.0.0` is bounded by the security group: the host group's only ingress rule is 443 from `ALLOWED_HTTPS_CIDR` (the owner's address), with no SSH, no port 80 and no `0.0.0.0/0` rule.
- `proxy.conf` is installed **mode 644** by `install_proxy_conf`. The stage runs with `umask 077`, so the plain download was mode 600 and the **non-root nginx (uid 101)** could not read it. The file holds no secret. The **TLS private key stays 640 root:101** (`install -m 640 -g 101`); readable by the proxy's group, not by other users. Prep verifies 644 and fails closed; `stage_up` re-checks `proxy.conf` 644 and `privkey.pem` 640 before `compose up`.

**Verified locally (`bash ops/hosted-demo/tests/test-host-fixes.sh`, 20 passed).** Real `docker compose config` on the unchanged base file: the written value resolves to `0.0.0.0:443 -> 8443`, the old value does not resolve to it, the unset default stays loopback `127.0.0.1:8443`. In a throwaway Linux container under `umask 077`: the real `install_proxy_conf` gives mode 644 and uid 101:101 reads it (byte-identical to `hosted/proxy.conf`); the old plain download is mode 600 and uid 101 **cannot** read it (the failure reproduced); the key is 640 `0:101`, readable by 101:101 and **not** by another uid. Static: the pre-`up` check precedes `compose up`, no `chmod` widens the key, the only host ingress is 443 from `ALLOWED_HTTPS_CIDR`, no ingress rule names `0.0.0.0/0`. The launch suite's one assertion on the old `443:8443` string was updated and checked by hand (the full launch suite was not run).
**Not verified:** nginx actually starting on a real host with these permissions (the live run proved the two fixes by hand; this adds the repeatable check), and the sign-out path.
