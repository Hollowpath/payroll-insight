# Hosted demo runbook: owner-run launch, smoke test, backup, restore check, teardown

Synthetic data only. Scope and costs: [hosted-demo-launch-plan.md](hosted-demo-launch-plan.md). Every script lives in `ops/hosted-demo/`. The owner runs every AWS-touching step; credentials stay in the owner's shell profile, never on a command line. Map of all hosted and AWS documents: [hosted-and-aws-guide.md](hosted-and-aws-guide.md).

> **Document type: current operational instructions, with recorded history.** Sections 1 to 12 and 18 to 24 are instructions for the scripts as they are now. Sections 13 to 17 are **recorded outcomes of earlier live runs**, kept as written, failures included. Section 19 is an earlier open-items list kept for context. Where a section's text predates the 2026-12-20 rehearsal it carries a dated update note; the text under the note is the original.
>
> **Status as of 2026-12-21.** The scripts passed offline checks against a stand-in AWS CLI (section 11) and have since **run against AWS**: five earlier live runs (sections 13 to 17), the Cognito-only account harness (three live runs: the first stopped at the RESEND check, then a full run and a targeted run), and a full rehearsal on 2026-12-20 ([deployment-verification-2026-12-20.md](deployment-verification-2026-12-20.md)). The AWS recheck (30 PASS, 0 FAIL) and a Cost Explorer review (account-wide, net USD 0.00 after credits for 2026-12-20 to 2026-12-21) were done on 2026-12-21; **the final invoice remains subject to AWS billing updates.** What is live, offline-only, pending or untested is in the ledger directly below.

> **Update, 1 January 2027.** A further rehearsal of revision `ffbe9fa` ran and was torn down: [deployment-verification-2027-01-01.md](deployment-verification-2027-01-01.md). Its 24-hour recheck and billing are pending. The ledger below describes the 2026-12-20 rehearsal.

## Current verification ledger
Sources: the offline suites, the Cognito-only harness runs, the 2026-12-20 rehearsal record (`docs/deployment-verification-2026-12-20.md`, tested revision `963c5d0a338a29c0780b12f0abfd494a10835002`) and the owner's and Codex's reports. **Codex is an AI coding assistant: its checks are AI-assisted review of material the owner supplied, not an independent human audit.** Nothing here comes from a new AWS call.

| Area | Status | Basis |
|---|---|---|
| Launch scripts, host stages, RDS, TLS with the local demo CA, 13 smoke checks | **Live** (2026-12-20) | Rehearsal record. The smoke checks passed with Git Bash curl using `--ssl-revoke-best-effort`; `50-smoke.sh` now applies it only for a Schannel curl in `local-ca` mode (offline-tested; the changed script itself has not run live) |
| Sign-in as Administrator, Payroll Officer and Employee | **Live** | Rehearsal record |
| Payroll, leave, overtime, substitute days, January and February runs, comparison | **Live** (synthetic data) | Rehearsal record |
| Payslip files against the database checksums (4 READY, 0 problems) and a CSV/PDF inspection | **Live** | Rehearsal record; Codex (an AI coding assistant) opened the files and compared the figures |
| Account lifecycle through the application (invite, resend, suspend, reinstate, email change, reset, cancel, revoke) | **Live** | Rehearsal record; one first-password challenge failed once and succeeded on retry |
| Cognito-only harness, RESEND by address, Q1 to Q10 | **Live, three runs**: the first (`v2612191755-f4d11d`) stopped at the RESEND check; then the full run `v2612200441-48bee5` and the targeted run `v2612200545-c18d46` (47 PASS, 0 FAIL) | Contract sections 8 and 9. The Q4 failure of the first run is kept; its fix came after that run and was proven by the second. Q5 to Q8 were last proven live by the full run |
| Browser Bedrock explanation | **Live, partly checked** | Displayed figures were correct; judged insufficiently informative. Backend job diagnostics and the usage budget were not checked; the provider invocation reaching London was not independently verified |
| Backup pair (quiesced, RDS and EBS) | **Created** | Restore **not tested** |
| Visual QA (13 findings, three roles, three viewports, both themes) | **Done on 2026-12-20; findings since addressed and verified locally** | The findings are kept as recorded in the rehearsal record. The fixes were verified locally, not on AWS. Cognito's earlier managed-login appearance was visually checked in the rehearsal; the application has been redesigned while Cognito kept its earlier managed-login branding, and their combined appearance remains unverified. Raw screenshots stay private |
| Teardown | **Live, verified** | `95-verify-gone.sh`: 30 PASS, no run resources by ID or name; a tagging API warning remained (reporting delay; corroborated by the 2026-12-21 recheck, next row); snapshots deleted; Codex (AI-assisted review of the owner's machine) checked that the local private files, CA, trusted certificate and hosts mapping were removed |
| Billing (2026-12-21) | **Reviewed, account-wide; final invoice pending** | Cost Explorer for 2026-12-20 to 2026-12-21, as reported by the owner: usage charges USD 0.2117278215, credits USD -0.211727828, net USD 0.00 when rounded to cents. These are account-wide figures, not an isolated rehearsal cost, and AWS billing updates may still change them. Billing for earlier runs (sections 13 to 17, the RDS rehearsals of 2026-12-04, the Cognito spikes and Bedrock attempts) is not covered. Detail: [deployment-verification-2026-12-20.md](deployment-verification-2026-12-20.md#billing-review-2026-12-21) |
| AWS recheck (2026-12-21, about 20:26 MYT) | **Live, verified** | `95-verify-gone.sh` again: 30 PASS, 0 FAIL, as reported by the owner. The tagging-index warning still listed the deleted Cognito user pool; a direct lookup of the pool returned not found and a `list-user-pools` query filtered by that pool's ID returned an empty array (this confirms that pool is absent; it does not show the region has no other pools), so the entry is treated as stale. The index had not cleared at that time. Detail: [deployment-verification-2026-12-20.md](deployment-verification-2026-12-20.md#follow-up-recheck-2026-12-21) |
| Offline suites | **Offline only** | Every suite passed in GitHub Actions run 50749185371 (workflow "Operational scripts (offline)", pull request, commit `7e34c01`, 2026-12-21): verification harness 116, account-lifecycle documentation and wiring 42, local CA 90 (+1 skipped on Linux), and the `pg_stat_statements` database suites ran rather than skipping. Counts for every suite: [hosted-and-aws-guide.md](hosted-and-aws-guide.md). These are the runner's own output; they were not re-run for this page |
| Not tested | **Untested** | Backup restore, an outside-CIDR connection test, expiry of a Cognito temporary password (needs a run kept past one day), SQS delivery in a full hosted run (section 22; it was verified earlier at the API level on 2026-12-10), the redesigned application together with Cognito's earlier managed-login branding, load or production scale, full accessibility coverage |

**Offline harness fix (2026-12-21).** `run-all.sh` once stopped at an interactive question for the MEMBER invitation email: the `invite` check in `test-verify-accounts-offline.sh` ran without its simulated observations file, so `observe()` fell back to the terminal. Fixed in two ways: that call now passes the file, and every offline harness call sets `VERIFY_NONINTERACTIVE=1`, so `observe()` and `read_code()` never open `/dev/tty` and a missing answer file is a FAIL ("needs an operator at a terminal"). Real runs do not set the variable and still ask. Two regression tests cover it. This changes only the offline tests and the prompt guard; it adds no live evidence.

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
For a walkthrough with 2026 payroll and both AI features, follow [section 26](#26-launch-checklist-manual-test-order-and-screenshot-handoff): it also needs the rehearsal clock and the account steps this list leaves out.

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
> **Update 2026-12-21 (the text below is kept as written at the time):** the statement that every script was unverified against real AWS is historical. Sections 13 to 17 record earlier live runs, and the 2026-12-20 rehearsal of `963c5d0` (`docs/deployment-verification-2026-12-20.md`) ran the launch, host stages, application, Cognito sign-in, payroll and teardown live. What is live, offline or pending now: the ledger at the top of this page.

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

**Smoke test with normal verification (required).** `50-smoke.sh` in this mode (1) checks the name reaches the Elastic IP, (2) runs curl against the **public** demo CA certificate with the host name still verified and never `-k`, and (3) runs `ops/hosted-demo/windows/smoke-system-trust.ps1`, which uses the **Windows certificate store and hosts file** (like the browser) with nothing bypassed. If that check does not pass, or PowerShell is not available, the smoke test **fails**; curl alone is not accepted. **Git Bash curl on Schannel.** Git for Windows' curl uses Schannel, which also needs certificate *revocation* status; the private demo CA's leaf has no CRL or OCSP address, so curl fails (`schannel: the revocation status is unknown`, exit 60) even though the chain is fine. In `local-ca` mode only, when `curl --version` names Schannel, `50-smoke.sh` adds `--ssl-revoke-best-effort` to every curl call and prints an `INFO curl uses Schannel` line. That tolerates only an *unavailable* revocation lookup: the chain to the demo CA (`--cacert`) and the host name are still verified, `-k`, `--insecure` and `--ssl-no-revoke` are never used, an OpenSSL curl and public-CA runs never get the flag, and the Windows-store check above stays independent and still decides the result. Offline coverage is in `tests/test-local-ca.sh`; it was proven live only by the rehearsal's manual use of the same flag, not yet by running the changed script.

Then, by hand, open `https://hr-demo.test/` in Edge or Chrome: it must load with **no certificate warning and no click-through**, and then sign in (section 6). The host's own HTTPS check (`up` stage) verifies against the uploaded public CA certificate, never `-k`.

**Still needs a live Cognito check (nothing here proves it; no AWS resource was created):**
1. `create-user-pool-client` accepts `https://hr-demo.test/api/auth/hosted/callback` and `https://hr-demo.test/login` (a non-public TLD is expected to be accepted for `https`; only the live call shows it).
2. After managed-login sign-in, Cognito redirects the browser back to that exact callback, the browser resolves it through the hosts file, and the app completes the sign-in (code exchange from the host is unaffected by your name).
3. The sign-out redirect to `https://hr-demo.test/login` is accepted and lands on the app.
4. The app starts with these `APP_HOSTED_*` values (`HostedRuntimeSettings.from` needs a Spring environment; offline only its address policy was run).
5. Browser behaviour on first load: no warning through the Windows store, session cookies set on the `.test` name, Firefox if you use it.
6. `smoke-system-trust.ps1` was only parsed offline; the `certutil` and hosts commands were never run. Revocation handling of a private-CA leaf with no CRL/OCSP in Schannel is expected to pass and is unverified.

> **Update 2026-12-21 (item 6 above is kept as written):** the revocation expectation was wrong. In the 2026-12-20 rehearsal a Git Bash curl using Schannel could not establish revocation status for the private-CA leaf; `50-smoke.sh` now adds `--ssl-revoke-best-effort` for that case only (section 17 and the ledger). The scripts' Windows-store and hosts steps ran in that rehearsal; items 1 to 5 are covered by the ledger at the top of this page, not by this list.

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

**Separate finding: the Git Bash curl failure.** From Git Bash, `curl` against the demo URL failed while the Windows probe passed. **The live error text was not captured in the record I have, so the live cause is not established.** One candidate reproduces locally: Git for Windows' curl here is built on **Schannel**, which checks revocation, and a certificate from the private demo CA carries no CRL or OCSP address. With a synthetic CA and leaf, `curl --cacert ca.pem https://...` ended `curl: (60) schannel: the revocation status is unknown` (exit 60), the same chain verified OK with OpenSSL, a wrong host name still failed (`CertGetNameString() failed to match`), and adding `--ssl-revoke-best-effort` (chain, trust and host name still verified, only an unavailable revocation lookup tolerated) returned 200. This shows the failure is *possible* and what it looks like; it does not show it was the live one. **Resolved after the 2026-12-20 rehearsal:** there, Git Bash curl on Schannel could not establish certificate revocation status, and `--ssl-revoke-best-effort` let all 13 smoke checks pass with verification still on (owner's report). `50-smoke.sh` now applies that flag itself, only when the method is `local-ca` and `curl --version` names Schannel; see the smoke-test paragraph in section 8. (The first sentences of this finding are kept as written at the time: no script was changed then, and `-k` and `--ssl-no-revoke` are still never used.) Next time, record the first line of curl's error and `curl --version`.

**Two proven host fixes, now permanent (`host-stages.sh`).**
- `HOSTED_PUBLISH=0.0.0.0:443`. `docker-compose.hosted.yml` writes `"${HOSTED_PUBLISH}:8443"`, so the value is the **host side only**; the old `443:8443` resolved to the invalid `443:8443:8443`. The docs (`hosted-containers.md`, the launch plan) said `443:8443`; corrected. Binding `0.0.0.0` is bounded by the security group: the host group's only ingress rule is 443 from `ALLOWED_HTTPS_CIDR` (the owner's address), with no SSH, no port 80 and no `0.0.0.0/0` rule.
- `proxy.conf` is installed **mode 644** by `install_proxy_conf`. The stage runs with `umask 077`, so the plain download was mode 600 and the **non-root nginx (uid 101)** could not read it. The file holds no secret. The **TLS private key stays 640 root:101** (`install -m 640 -g 101`); readable by the proxy's group, not by other users. Prep verifies 644 and fails closed; `stage_up` re-checks `proxy.conf` 644 and `privkey.pem` 640 before `compose up`.

**Verified locally (`bash ops/hosted-demo/tests/test-host-fixes.sh`, 20 passed).** Real `docker compose config` on the unchanged base file: the written value resolves to `0.0.0.0:443 -> 8443`, the old value does not resolve to it, the unset default stays loopback `127.0.0.1:8443`. In a throwaway Linux container under `umask 077`: the real `install_proxy_conf` gives mode 644 and uid 101:101 reads it (byte-identical to `hosted/proxy.conf`); the old plain download is mode 600 and uid 101 **cannot** read it (the failure reproduced); the key is 640 `0:101`, readable by 101:101 and **not** by another uid. Static: the pre-`up` check precedes `compose up`, no `chmod` widens the key, the only host ingress is 443 from `ALLOWED_HTTPS_CIDR`, no ingress rule names `0.0.0.0/0`. The launch suite's one assertion on the old `443:8443` string was updated and checked by hand (the full launch suite was not run).
**Not verified:** nginx actually starting on a real host with these permissions (the live run proved the two fixes by hand; this adds the repeatable check), and the sign-out path.

## 18. Synthetic Payroll Officer and Employee accounts (repeatable; offline-tested; see the ledger for live status)
> **Update 2026-12-21 (the text below is kept as written at the time):** the Payroll Officer and Employee accounts were exercised live in the 2026-12-20 rehearsal (sign-in as all three roles). Section 25 has the ledger.

Needs a run with the stack up (`40-stages.sh <run> all` done) and the Admin able to sign in. One Officer and one Employee per run; every credential stays in `.local/hosted-demo/<run>/private/` and is deleted by teardown. Nothing here is verified against real AWS.

| # | Who | Step |
|---|---|---|
| 1 | Owner | `bash ops/hosted-demo/25-accounts.sh <run>`: creates the Cognito users `demo-officer` and `demo-employee` (invitation suppressed, no email or phone attribute, random permanent passwords in `private/officer-password.txt` and `private/employee-password.txt`). Run it after `20-cognito.sh`, once per run (a second run is refused); it does not touch the application and uploads nothing to the bucket. The Officer's subject stays in `private/officer.env`. |
| 2 | Admin | Sign in as `demo-admin`. In **Add employee** create the Payroll Officer (role Payroll Officer) and one Employee, each with a synthetic profile and an `example.invalid` login email. The accounts are passwordless and cannot sign in yet. Only one Officer can exist. |
| 3 | Owner | `bash ops/hosted-demo/40-stages.sh <run> link-officer`. Runs the existing operator command `link-officer` on the host. Every attempt stages the subject from `private/officer.env` to `secrets/officer.env`, runs the stage, then deletes the object and confirms it is gone (even after a failure). Output is `command=link-officer result=CREATED`, and a repeat gives `NO_CHANGE`. `refused reason=OFFICER_ACCOUNT_MISSING` means step 2 was not done; the stage is safe to run again. |
| 4 | Owner | `EMPLOYEE_NO=<number> bash ops/hosted-demo/40-stages.sh <run> employee-account` prints `INFO account-id <uuid>`: the Employee's application account id, read as `hrpayroll_app` (no screen shows it). The employee number is on the employee's page. |
| 5 | Admin | In the signed-in Admin tab, open the browser console and run the call below, with the account id from step 4 and the contents of `private/employee-sub.txt`. Expect `201`. The Admin role, the Employee-only target and the CSRF header are enforced by the server; the call is audited. |
| 6 | Officer, Employee | Sign in at the managed login page with the usernames and passwords from the private files. Each lands on their own navigation; the Officer sees no Admin screens and the Employee sees no Payroll. |

```js
// step 5, in the Admin's signed-in tab (replace both placeholders; nothing is stored)
const me = await fetch('/api/auth/me').then(r => r.json());
const bound = { 'Content-Type': 'application/json', 'X-XSRF-TOKEN': me.csrfToken, 'X-Expected-Account': me.userId };
await fetch('/api/identity-links', { method: 'POST', credentials: 'same-origin',
  headers: bound,
  body: JSON.stringify({ userId: '<account id from step 4>', subject: '<employee subject>' }) }).then(r => r.status);
```
Refusals: `403` means the caller is not the Admin or the target is not an Employee account (an Admin or Officer link is operator-only); `409` means the account or the subject is already linked. Replacing or revoking a link is not part of the demo (the owner decision of 2026-12-04 in `hosted-runbook.md`): rebuild the environment instead.

**Recovery (exact steps).** Never re-run `25-accounts.sh` for a run that has its users: it is refused, and creating another user or changing a password is not part of recovery.
- *`FAIL ... OFFICER_ACCOUNT_MISSING`:* the Admin creates the Payroll Officer in **Add employee** (step 2), then run the same `40-stages.sh <run> link-officer` again. It restages the same subject from the private file; no user is created and no password changes.
- *`FAIL could not delete secrets/officer.env`:* run the `aws s3 rm s3://<bucket>/secrets/officer.env` command the line prints (the bucket name is `BUCKET` in the run's `state.env`), then run `link-officer` again, which stages, removes and checks the object again. Until a run ends with `PASS secrets/officer.env is not in the bucket`, assume the object may still exist; teardown deletes the whole bucket.
- *`FAIL secrets/officer.env is still in the bucket`:* the deletion reported success but the object is present. Delete it as above and run the stage again.
- *`FAIL cannot confirm secrets/officer.env is gone`:* S3 did not answer with "not found" (for example a 403 because the profile cannot list the bucket, or a network error), so absence is unconfirmed. Fix the cause or check the object in the console; only a 404 counts as gone. The same rule now applies to `secrets/master.pw` and `secrets/cognito.env`.
- *`private subject file is missing`:* the user still exists, so read its subject again without creating anything or printing it, then re-run the stage:
  `aws cognito-idp admin-get-user --user-pool-id <COGNITO_POOL_ID from state.env> --username demo-officer --query "UserAttributes[?Name=='sub'].Value | [0]" --output text | tr -d '\r' | sed 's/^/OFFICER_SUB=/' > .local/hosted-demo/<run>/private/officer.env`
- *An interrupted `link-officer` (Ctrl-C = SIGINT, or SIGTERM):* the driver attempts the cleanup, prints `CLEANUP CONFIRMED` only when S3 itself says the object is absent (otherwise `CLEANUP NOT CONFIRMED`, with the object possibly still present), and exits 130 (SIGINT) or 143 (SIGTERM). If the host command was sent and had not finished, it prints `UNKNOWN: the host command may still be running ... its outcome is unknown`: wait for it to end (Session Manager history for the instance shows it), then run `link-officer` again, which is safe to repeat. If the cleanup was not confirmed, delete and check the object as above.

Offline check: `bash ops/hosted-demo/tests/test-launch-offline.sh` (section E2). It covers the user creation order, that no password or subject reaches the output, the AWS calls or the run state, a missing Officer account followed by a successful retry with byte-identical private files, an S3 deletion error, an object still present, an inconclusive (403) check, a missing private file, unsafe or missing `EMPLOYEE_NO`, and that teardown deletes both users. The host stages are verified separately against a disposable PostgreSQL 16 in Docker (`bash ops/hosted-demo/tests/test-link-stages-local.sh`, 19 checks): `employee-account` runs every query as `hrpayroll_app` (and fails visibly when that role loses `SELECT`), returns only an active Employee account, and refuses unsafe input before any query; `link-officer` handles a missing Officer account then a successful retry and a no-op, never leaks the subject or password, and removes its temporary files. The operator container itself is a stand-in there (the real command is covered by `HostedProvisioningIT` and `HostedStartupIT`); none of this has run against real AWS, RDS or Compose on the host.

## 19. Open items before a full-module rehearsal (written before the 2026-12-20 rehearsal; kept for context)
> **Update 2026-12-21 (the text below is kept as written at the time):** the rehearsal clock (item 1) and the browser explanation (item 2, PostgreSQL delivery only) were run live on 2026-12-20; the Admin checklist (item 3) is the one used. "Never run live" and "Neither has been run on AWS" below describe the state before that rehearsal. See the ledger at the top of this page.
1. **Paid months: implemented as the isolated synthetic rehearsal clock (section 20); offline-tested only, never run live.** Hosted mode still rejects the demonstration clock and the seeders, and the standard clock guard is unchanged. Without the rehearsal clock a fresh database cannot reach Paid: payroll is 2026 only, a month can be calculated only before the next month starts (Asia/Kuala_Lumpur), submission opens at 18:00 on its last working day, and every earlier month must be Paid first.
2. **AI explanation setup.** The Bedrock Mantle path over PostgreSQL delivery is now an optional launch input (`EXPLANATIONS=bedrock-mantle`, off by default) with its IAM statement, hop limit, settings and offline tests: section 21. SQS delivery remains a separate, unwired verification item with its own queues, permissions and cleanup: section 22. Neither has been run on AWS.
3. **Admin prerequisites and the payslip PDF** are an exact checklist in section 23 (two steps have no UI), and the PDF worker can now be enabled at launch (`DOCUMENTS_WORKER=yes`).

## 20. Isolated synthetic rehearsal clock (implemented; offline-tested; used in the 2026-12-20 rehearsal)
> **Update 2026-12-21 (the text below is kept as written at the time):** the rehearsal clock was used live on 2026-12-20 (January and February payroll runs). Its other behaviours are still offline-proven only; see the ledger at the top of this page.

**What it is.** A second business clock, `RehearsalClock` (real time plus an advancing offset), that lets the Officer and Admin take January and then February through the normal hosted screens in one disposable run. It is **not** the demonstration clock (`app.demo.time.*`), which hosted mode still refuses. Every payroll rule (window, 18:00 submission, month order, roles, revisions, idempotency) runs unchanged on the same `Clock`; only the instant it returns differs. Authentication, sessions, tokens, leases and the Bedrock daily budget stay on operational (real) time.

**Gates: all must hold or the backend refuses to start.**
1. Profiles `hosted` and `rehearsal` (set by the launch as `HOSTED_PROFILES=hosted,rehearsal`), and never `local`. The `rehearsal` profile without `app.rehearsal.time.enabled=true`, or the settings without the profile, is refused.
2. The app origin is a reserved name (`.test`, `.example`, `.internal`), so only the domain-free launch (`CERT_METHOD=local-ca`, one viewer's `/32`) can activate it. `10-launch.sh` refuses `REHEARSAL=yes` for any other launch before any AWS call.
3. A database marker row (`rehearsal_marker`, migration V22) naming this run (`APP_REHEARSAL_RUN_ID`). The provision stage writes it with the migration role; the runtime role has `SELECT` only. Its lifetime is the earlier of 24 hours and the teardown deadline, and the table's constraint caps it at 24 hours.
4. The offset is an ISO-8601 duration within 400 days.

**While running.** The marker's expiry is checked in real time on every use of the business clock. After expiry every business read and write fails with HTTP 503 ("The synthetic rehearsal window has ended"); nothing falls back to real business time. A restart after expiry refuses to start. Tear the environment down.

**Showing and recording time.** The signed-in pages show no banner, clock label or developer wording: the product screens read as the product, and the tab title is "Payroll Insight". The operator reads the clock from `GET /api/system/info` (business time, real time and the real-time end) and from the audit trail. After expiry every screen that needs the server shows the plain error "This environment is no longer accepting changes or payroll actions, so this action was not completed." (the frontend maps the server's 503). New accounts get neutral display names (the first Admin is "Administrator"; the Officer and Employee names are whatever the Admin enters). At each start of the rehearsal runtime the application audits `REHEARSAL_CLOCK_STARTED` (first start) or `REHEARSAL_CLOCK_ADVANCED` (a later start with a new offset), recording the run id, the real instant, the business instant, the offset and the marker expiry. Audit and revision timestamps themselves carry rehearsal time.

**Steps (owner).**
1. Launch with `REHEARSAL=yes` plus the local-ca inputs of section 12. The provision stage writes the marker and a placeholder offset (`PT0S`) that is never booted.
2. Run the up stage with the January target, so the FIRST rehearsal boot is already aimed at 19:00 on January's final working day: `REHEARSAL_TARGET=2026-01-30T19:00:00+08:00 bash ops/hosted-demo/40-stages.sh <run> up` (or with `all`). For a rehearsal run both refuse to start without a target, before any host call.
3. Officer and Admin take January through prepare, calculate, both declarations, submit, approve and record payment. February is refused until January is **Paid**.
4. Advance with `REHEARSAL_TARGET=2026-02-27T19:00:00+08:00 bash ops/hosted-demo/40-stages.sh <run> rehearsal-clock` (it re-aims `stack.env` and recreates the backend; the session and all data survive), then the same for February; open the PDF and compare the two months.
Business time advances in real time after each restart (January's window closes at 00:00 on 1 February, Kuala Lumpur), and the whole run must fit inside the marker's window. The `rehearsal-clock` stage is not part of `all`; `up` and `all` take the first target.

**Verification status.**
| Item | Status |
|---|---|
| Pure rules and the clock (all gates, wrong run, missing marker, expiry after start, no fallback) | `RehearsalClockTest` (9 tests) and `ClockConfigTest` (4 tests, the real `ClockConfig` wiring from profiles and properties): run and passing |
| No banner or label in the signed-in layout; the plain refusal message after expiry | `App.test.tsx` and `HostedAuth.test.tsx`: run and passing |
| Launch gate, host offset calculation, stage driver | `test-inputs-cert-payslip.sh` and `test-launch-offline.sh`: offline, passing |
| January and February through the lifecycle on PostgreSQL, February refused before January is Paid, marker table grants and constraints, wrong run, missing marker, expiry while running, both clocks audited | `RehearsalLifecycleIT` (4 tests) and `RehearsalMarkerIT` (2 tests): run against PostgreSQL 16 in Docker, passing. A full hosted boot with the `hosted,rehearsal` profiles is **not** exercised (the lifecycle test installs a `RehearsalClock` the way a restart would, and `ClockConfigTest` covers the wiring without a database) |
| Provision-stage marker insert (real V22 migration, migration role writes, runtime role read-only) | `test-provision-local.sh`: run against PostgreSQL 16 in Docker, passing |
| Packaged startup and restart: the real hosted backend image with `hosted,rehearsal`, the shipped Compose files, the real `rehearsal_set_target` and `stage_rehearsal_clock` recreating the backend, the app's reported business time, real time and deadline before and after, the audit sequence, the Admin's payroll prerequisites and a January run produced through the real application APIs (Admin and Officer sessions) whose run-detail page, employee breakdown, approved revision and checksum are checked before and after the restart, a write refused 503 after expiry while running, and an expired marker refusing a real startup | `smoke/hosted-rehearsal-clock.mjs` (`cd smoke && node hosted-rehearsal-clock.mjs`; needs Docker, Chrome and `npm install` in `smoke/`): 27 of 27 checks, run locally. Stand-ins are listed under this table |
| Anything on real AWS | **Pending** |

**What the packaged run used.** *Real:* the shipped backend, migrate, operator and frontend images (built from the Dockerfiles); the profiles `hosted,rehearsal`; Flyway V22; PostgreSQL 16 with verified TLS; the packaged proxy and SPA; the first-Admin operator command; the host-stage functions `rehearsal_offset`, `rehearsal_set_target` and `stage_rehearsal_clock` and the provision stage's marker SQL (extracted from `host-stages.sh`); `docker compose up --force-recreate --wait`; Chrome signed in through the proxy. *Stand-ins:* the identity provider (`HostedRehearsalStub`); `aws` (only the stage report upload); the existing local overlay `docker-compose.hosted-rehearsal.yml` and a named volume in place of the host's `/srv/hrp/documents` bind (a local override file); no SQL stands in for January any more: the payroll prerequisites (section 23), both employees, the Officer link (real operator command), the January lifecycle, the PDF worker and the optional Mantle settings all go through the real APIs, the real stages' functions and the real image; the host's Session Manager, S3 and EC2 layers, the Linux host user and mount checks of `stage_up`, and `40-stages.sh` itself, none of which ran. An earlier version of this smoke test used a hand-written Paid January row with a stub canonical payload; that fixture made the run-detail endpoint return 500 (a `NullPointerException`). With a run produced by the real APIs the endpoint, the employee breakdown and both pages return 200 and render, before and after the restart, so the 500 was a fixture artefact and no application change was made. The exact line of the exception in the application was not traced.

## 21. Optional: Bedrock Mantle explanations over PostgreSQL delivery (off by default; offline-tested; one browser explanation observed on 2026-12-20, partly checked)
> **Update 2026-12-21 (the text below is kept as written at the time):** a browser-requested explanation of February pay was observed on 2026-12-20, with Bedrock configured for London. The provider invocation, the backend job record and the attempt budget were **not** independently checked. See the ledger at the top of this page.

**Turn it on** at launch with `EXPLANATIONS=bedrock-mantle` (optional `BEDROCK_REGION`, default `eu-west-2`; optional `BEDROCK_MODEL_ID`, default `openai.gpt-oss-20b`). Without it nothing below happens: no IAM statement, no hop-limit change, no setting in `stack.env`. Delivery is PostgreSQL polling only; `EXPLANATIONS=sqs` is refused (section 22). The shared daily attempt cap keeps its default of 10 per UTC day, and a daily limit saves the breakdown with no provider call.

**AI Payroll Review has its own switch, also off by default.** To turn both features on:

```bash
export EXPLANATIONS=bedrock-mantle
export HRPAYROLL_REVIEW_PLANNER_ENABLED=true   # true, false or unset
```

`true` without `EXPLANATIONS=bedrock-mantle` is refused before anything is created. Both are read at launch only. The planner uses the same model, region, client and IAM statement, so the launch adds no permission for it; `run.env` records the switch and the provision stage adds `HRPAYROLL_REVIEW_PLANNER_ENABLED=true` to `stack.env`. The shipped limits stay: an 8 second wait, 50 calls per UTC day per running backend (counted in memory, separate from the explanation budget), and built-in rules whenever the planner is not used. What it is sent does not change: language, coded topic words, the previous intent and checks, a yes/no context flag and the lists of allowed codes.

**Check by hand: AI Payroll Review** (needs two Paid months, here January and February). As Admin or Payroll Officer, open the February payroll run, go to **AI Payroll Review** and ask:

- English: `Why did total net pay increase from the previous month?`
- Malay: first switch **Answer language** to **Bahasa Melayu**, then ask `Kenapa jumlah gaji bersih meningkat berbanding bulan sebelumnya?` The page sends the selected language with every question, so with English selected the answer and badge are in English.

Read the badge on each answer:

| Badge starts with | Meaning |
|---|---|
| `AI-assisted planning` / `Perancangan berbantukan AI` | A planner reply was received and accepted. The figures are still computed by the server |
| `No AI model output was used` / `Tiada output model AI digunakan` | The planner is on, but the call failed, timed out, was over a limit or its reply was rejected. The backend log has a `Review planner ...` warning for a failed call or an unusable reply, not for a limit |
| `No AI model was used` / `Tiada model AI digunakan` | The planner is not on, or this question is one the review answers without it (a work date, a weekend rate) |

**Check by hand: Explain my pay.** As an Employee with a Paid payslip, choose **Explain my pay**, then **Get an AI-assisted explanation**, and wait for the page to update. No button means the feature is off. Use a payslip that has not been asked about before.

| What the page says | Meaning |
|---|---|
| `AI-assisted explanation — an Amazon Bedrock model chose which points to show first. ...`, | A model reply was accepted. No separate list appears: the model only chooses the order of the points under **What your saved payslip shows**, which may be unchanged |
| `Saved breakdown — an Amazon Bedrock explanation was attempted but not used.` | Fallback |
| `Saved breakdown — the daily limit for provider-assisted explanations was reached, so no provider was asked.` | The daily cap of 10; nothing was sent |

The saved record holds the same outcome (`payslip_explanation.status` `SUCCEEDED` or `FALLBACK`, and `last_error_code`). The page and the badge are what the application recorded. Neither proves that AWS served or billed a call: for that, check CloudWatch in the Bedrock region, namespace `AWS/BedrockMantle` ([AWS: Mantle metrics](https://docs.aws.amazon.com/bedrock/latest/userguide/monitoring-mantle-metrics.html)), for `Inferences` and token counts at the times you asked. Bedrock model invocation logging does not cover this endpoint. The review planner has had no live check, and its 300 token reply limit with this model is untested live.

**What the launch does when it is on**
- **Host role:** exactly one extra statement, `{"Effect":"Allow","Action":["bedrock-mantle:CreateInference"],"Resource":"arn:aws:bedrock-mantle:<region>:<account>:project/*"}`. No other Bedrock action, no bearer-token action, no queue permission.
- **Instance metadata:** `HttpTokens=required` stays, and `HttpPutResponseHopLimit=2` is added, because the backend runs in a container and one hop cannot reach the instance role.
- **`run.env`:** `EXPLANATIONS`, `BEDROCK_REGION`, `BEDROCK_MODEL_ID` (names and ids only).
- **Provision stage:** writes six settings into `stack.env` through `explanation_kv`: `HRPAYROLL_EXPLANATION_WORKER_ENABLED=true`, `..._BEDROCK_ENABLED=true`, `..._BEDROCK_REGION`, `..._BEDROCK_MODEL_ID`, `..._BEDROCK_API=mantle`, `..._DELIVERY_MODE=postgres`. `docker-compose.hosted-demo.yml` passes them to the backend only, with explicit off defaults (never empty strings: an empty delivery mode would not mean the default). Credentials come from the AWS SDK default chain, that is, the instance role; none is configured anywhere.

**IAM, checked against AWS documentation (read in this session)**
- `bedrock-mantle:CreateInference` on `arn:aws:bedrock-mantle:*:*:project/*` is what AWS's managed policy [AmazonBedrockMantleInferenceAccess](https://docs.aws.amazon.com/aws-managed-policy/latest/reference/AmazonBedrockMantleInferenceAccess.html) grants for inference, and [the Bedrock projects page](https://docs.aws.amazon.com/bedrock/latest/userguide/security-iam-projects.html) shows the project ARN form `arn:aws:bedrock-mantle:<region>:<account>:project/<id>`. The launch narrows the region and the account.
- AWS's [instance metadata guide](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/configuring-instance-metadata-options.html) recommends a hop limit of 2 for instances that run containers and require IMDSv2. A different Bedrock page recommends 1 to keep containers away from the instance role; this launch needs the backend container to reach the role, so it uses 2, which means every container on the host can reach the role's credentials (the proxy, frontend and one-shots hold no AWS code, and the host has no other rights).
- **Not stated by those pages, so unverified:** that a SigV4 call to `/v1/chat/completions` is authorized by `CreateInference` alone (an AWS blog post says so; I did not read it in full); whether a default project exists, or whether `project/*` covers a call made without a project; the SigV4 signing name (the application uses `bedrock-mantle`, per `docs/bedrock-explanations.md`); model access and region availability of `openai.gpt-oss-20b`. If the first live call is denied, read the denial and widen the statement only as far as it says.

**Tested offline** (no AWS, no credentials): `test-inputs-cert-payslip.sh` (validation, SQS refused), `test-launch-offline.sh` section E5 (default has no statement and no hop change; on adds exactly the one statement and the hop limit; valid JSON; no RDS, Cognito, EC2 or SQS rights), `test-provision-local.sh` (stack.env has exactly the six settings, an invalid region stops the stage), `test-explanation-wiring.sh` (the shipped Compose files resolve to off by default and to the six settings only for the backend), and the packaged smoke test: the real backend image boots with the Mantle settings **and no AWS credentials**, restarted by the real stage, and the Employee's explanation reports `NOT_REQUESTED` (default off: `UNAVAILABLE`). It submits nothing, so no provider call is made and `payslip_explanation` stays empty.

**Pending until you run it on AWS:** the instance role actually reaching the endpoint from the container (IMDS, hop limit), the IAM statement being accepted, the first explanation submitted and polled **in the browser**, the saved result and its label, the budget row, teardown (nothing extra is created, so `95-verify-gone.sh` is unchanged) and billing. Evidence to save: the run's `EXPLANATIONS_USED`, the `jobState` sequence, `payslip_explanation` (`status`, `processed_via`, `last_error_code`, no text), the budget count, and any AccessDenied line.

## 22. SQS delivery: a separate hosted verification item (not wired into the launch; verified at API level on 2026-12-10, untested in a full hosted run)
> **Correction 2026-12-21 (the text around it is kept as written at the time):** SQS delivery was **untested in the full hosted rehearsal** of 2026-12-20, which used PostgreSQL delivery. It was verified earlier at the **API level**: an owner-observed live smoke test on 2026-12-10 against London SQS and Bedrock (`docs/bedrock-explanations.md`, "London, SQS and Mantle (2026-12-10)"). So "no live verification" in the heading means no verification inside a full hosted run, and the queue lifecycle through the launch scripts remains undone.

SQS adds resources the launch does not create or tear down today, so it is **not** part of `EXPLANATIONS=bedrock-mantle`. Do it as its own run after section 21 has passed.
- **Queues:** a standard queue and a dead-letter queue in the Bedrock region, with the settings in `docs/bedrock-explanations.md` ("Queue setup"): visibility timeout 150 s, receive wait 20 s, retention 1 day, SSE-SQS, DLQ retention 4 days, redrive `maxReceiveCount` 10. Tag both `Project=hrp-demo` and `RunId=<run>` so teardown and the sweep can find them.
- **Application settings:** `hrpayroll.explanation.delivery-mode=sqs`, `hrpayroll.explanation.sqs.queue-url` and `.region` (both required; startup calls `GetQueueAttributes` once and fails closed if the queue is unreachable). Migration V20 comes with the normal migrate stage.
- **IAM, additionally:** `sqs:SendMessage`, `sqs:ReceiveMessage`, `sqs:DeleteMessage` and `sqs:GetQueueAttributes` on the **main queue's ARN only**, nothing on the DLQ.
- **Launch work that does not exist yet:** queue creation with the tags, the extra IAM statement and the six-plus-two settings, queue deletion in `90-teardown.sh` (the DLQ is inspected first and is empty or its contents are accepted for deletion), a "queue gone" check in `95-verify-gone.sh`, and a line in the cost estimate. Until these exist, create and delete the queues by hand and record each in the verification record.
- **Verify live (owner):** the smoke test in `docs/bedrock-explanations.md` (relay only, then the consumer), `processed_via='SQS'`, empty main queue and DLQ, one provider invocation; then teardown with the queues confirmed gone and a billing check a day later. **Pending**, like everything else on AWS.

## 23. Admin checklist for a fresh hosted run: payroll prerequisites, then the payslip PDF
Every step below was run through the application's own API by the packaged smoke test (`smoke/hosted-rehearsal-clock.mjs`, signed in as the Admin through the proxy), so the request shapes are verified; the UI column says whether a screen exists for the same step. Do them in this order, after the accounts of section 18. Nothing here is verified on AWS.

| # | Prerequisite | Where | Notes |
|---|---|---|---|
| 1 | **Company payroll settings** (employer name, work jurisdiction) | UI: **Company payroll**, "Employer and work jurisdiction", **Save settings**. API: `PUT /api/payroll/settings` `{employerName, workJurisdiction:"SELANGOR"}` | Required before the calendar can be completed. |
| 2 | **Forfeiture policy** for 2026 | UI: **Company payroll**, "Holiday-pay forfeiture policy (2026)": tick the confirmation, **Declare**. API: `POST /api/payroll/forfeiture-policy` `{applies:false}` | Declared once, immutable. "Applies" is outside the supported profile and blocks payroll. |
| 3 | **Holidays**: exactly **5 mandatory**, one of each kind (Workers' Day, Agong's birthday, Ruler's birthday / Federal Territory Day, National Day, Malaysia Day), and exactly **6 selected**; none unclassified | UI: **Holidays**, "Add a holiday" (Type, and "Mandatory category" for mandatory ones). API: `POST /api/leave/holidays` `{date, name, type:"MANDATORY"\|"SELECTED_SIX", mandatoryKind}` | The owner-approved synthetic set is in `browser-flows.md` Flow 3 (1 May, 1 Jun, 31 Aug, 16 Sep, 11 Dec mandatory; 17 and 18 Feb, 31 May, 17 Jun, 25 Aug, 25 Dec selected). The additional federal day (20 March) is not needed to complete. The application derives the statutory replacement days itself. Payroll month locks refuse calendar changes in a Submitted, Approved or Paid month, so enter the whole calendar before the first run. |
| 4 | **Mark 2026 Complete** | UI: **Holidays**, tick the notice confirmation, **Mark 2026 Complete**. API: `POST /api/leave/calendar-years/2026/complete` `{noticeConfirmed:true}` | Refused with the blockers listed if step 1 or 3 is incomplete. |
| 5 | **Employees**: the Payroll Officer and the Employee(s) | UI: **Add employee**. API: `POST /api/employees` | Salary at most RM 4,000 for overtime to be supported; joined on a date before the first payroll month. |
| 6 | **Sign-in links** | Section 18 | Operator command for the Officer; authenticated API call (no UI) for Employees. |
| 7 | **Work jurisdiction, per employee** | UI: **Employee** page, "Work jurisdiction", **Declare work jurisdiction**. API: `POST /api/employees/{employeeId}/jurisdiction` `{jurisdiction:"SELANGOR", effectiveFrom:<join date>, reason}` | `{employeeId}` is the **employee** id (in the employee page's address). Payroll readiness fails without it. The Officer and the Employee see it read-only. |
| 8 | **Tax-profile declaration, per employee** | UI: **Employee** page, "Payroll tax declaration", **Record tax declaration** (every item is stated; "Not declared" is a stated unknown). API: `POST /api/employees/{employeeId}/tax-declaration` | The tax fields on the **Add employee** form are an employee-level summary; the payroll reads this separate declaration, which the create call does not write (checked in the code: `EmployeeService` never writes `employee_tax_declaration`). The **Employee** page also has **Contribution history** (Act 4 SOCSO and Act 800 EIS) with the same pattern. |
| 9 | **Occupational classification, per employee** | UI: **Employee** page, "Declare a classification". API: `POST /api/employees/{employeeId}/classification` `{classification:"STANDARD_NON_MANUAL", effectiveFrom, reason}` | Required by the payroll readiness checks. |
| 10 | **Run the month** | Officer: **Payroll**, Prepare a run, Calculate, Declare month-end inputs, Submit. Admin: Declare no unsupported wage items, Approve, Record payment. | Dates, order and the clock are section 19 and section 20. |

**Steps with no supported UI:** only the sign-in links of step 6 (the Officer's operator command and the Employee's console call); `docs/hosted-account-management.md` replaces both with the invitation screen. Steps 7 and 8 now have screens. The console snippet below is kept for reference and for deployments that predate the screens.

```js
// in the Admin's signed-in tab; send once per call (replace the placeholders)
const me = await fetch('/api/auth/me').then(r => r.json());
const bound = { 'Content-Type': 'application/json', 'X-XSRF-TOKEN': me.csrfToken, 'X-Expected-Account': me.userId };
const post = (url, body) => fetch(url, { method: 'POST', credentials: 'same-origin', headers: bound, body: JSON.stringify(body) }).then(r => r.status);
await post('/api/employees/<employeeId>/jurisdiction', { jurisdiction: 'SELANGOR', effectiveFrom: '<join date>', reason: 'Company work jurisdiction' });
await post('/api/employees/<employeeId>/tax-declaration', { effectiveFrom: '<join date>', taxResidency: 'RESIDENT', category1: 'YES', priorEmployerIncome: 'NO', tp1OptionalClaims: 'NO', zakat: 'NO',
  disability: 'NO', dependants: 'NO', benefitsInKind: 'NO', livingAccommodation: 'NO', additionalRemuneration: 'NO', specialTaxRegime: 'NO', reason: 'Starting supported profile' });
```

### The bilingual payslip PDF
- **Enable it at launch** with `DOCUMENTS_WORKER=yes` (off by default). Before this change the launch had no way to set it: `host-stages.sh` read a variable the driver never passed. The launch now records it in `run.env`, and the provision stage writes `HRPAYROLL_DOCUMENTS_WORKER_ENABLED=true` into `stack.env`.
- **Prerequisites already shipped:** migration V14 releases the glossary `PSG-2026-01` (an owner self-review of AI-assisted wording, not an independent translation), and the Noto Sans fonts are bundled (Latin, Greek and Cyrillic: a name in another script stays pending). The payslip volume is the separate EBS volume of section 6.
- **When it renders:** a payslip document is created for **every** included employee (the Officer too) when payment is recorded, and the worker renders it on its next cycle. The packaged smoke test, whose local overlay shortens the cycle to 5 seconds, saw it READY within seconds; without that overlay the defaults are a 30-second initial delay and a 15-second cycle, so allow about a minute.
- **Verify after Record payment:** (1) the Employee's **Payslips** page shows the month Paid and **Download PDF** instead of "Your payslip is being prepared"; (2) **Company payroll** shows "Release PSG-2026-01 is in force and verified" (a database without V14 leaves every document pending); (3) `bash ops/hosted-demo/40-stages.sh <run> verify-payslips` reports every READY row has a file with the stored size and SHA-256 (counts only); (4) the downloaded file starts with `%PDF` and its SHA-256 equals the stored checksum (the smoke test checks this, and that the same bytes download again after the backend is recreated); (5) **you** open the PDF and read both languages. The English and Bahasa Malaysia text is not machine-checked anywhere.
- **If it stays "being prepared":** the worker flag (`docker compose exec backend printenv HRPAYROLL_DOCUMENTS_WORKER_ENABLED`), V14 applied, a name outside the supported scripts, or a full or unmounted volume.

## 24. Optional: account lifecycle on a disposable email-sign-in pool: invitations, suspension, reset, verified email change, real-email Administrator (off by default; offline-tested; harness run live twice; exercised in the 2026-12-20 rehearsal)
> **Update 2026-12-21 (the text below is kept as written at the time):** the Cognito-only harness ran live three times (the first stopped at the RESEND check; then the full run `v2612200441-48bee5` and the targeted `v2612200545-c18d46`, 47 PASS and 0 FAIL), and the 2026-12-20 rehearsal exercised invitations, resend, suspension, reinstatement, email change, reset, cancellation and revocation through the application. The "Still unverified" list below is the state before those runs and is kept for the record; the current state is in the ledger at the top of this page and `docs/hosted-account-lifecycle-contract.md` sections 8 and 9.


**What it is.** An explicit opt-in launch mode that makes the Employee path of `docs/hosted-employee-invitations.md` work in the demo: the pool signs in by **email**, only an administrator can create users, recovery is by the verified email, and the app (not a script) creates the rehearsal Employee's Cognito account when the Admin presses **Send invitation**. The default launch (invitations off) is unchanged: the legacy synthetic flow (username pool, `admin_only` recovery, a synthetic Admin with a permanent password, Employees linked by subject as in section 18). **With the opt-in, `ADMIN_EMAIL` is required**: there is no synthetic `.invalid` Administrator in this mode, and the launch refuses to start without a valid real address (and refuses `ADMIN_EMAIL` without the opt-in). Nothing in this section has run against AWS.

**Turn it on** (at launch; the pool's sign-in name cannot be changed afterwards, so it is a launch decision):

```
EMPLOYEE_INVITATIONS=yes  INVITATION_VALIDITY_DAYS=1   # 1 to 7 whole days; default 1
ADMIN_EMAIL=you@your-inbox.tld                          # REQUIRED with the line above: a real inbox you control; give it again to 20-cognito.sh
```

| Piece | What the scripts do |
|---|---|
| `10-launch.sh` | Records the choice. Sets the instance hop limit to 2 (IMDSv2 stays required) so the backend **container** can use the instance role. The host policy at launch is unchanged (S3, and Bedrock if chosen): it holds **no** Cognito right. |
| `20-cognito.sh` | Creates the pool with email sign-in, verified email, admin-only creation, verified-email recovery, Cognito's default email sender, an invitation email that names the demo site, and a temporary-password validity of `INVITATION_VALIDITY_DAYS` days. It also sets `AttributesRequireVerificationBeforeUpdate=email` (a changed login address stays unverified, and the old one in force, until its code is confirmed) and lets the app client request the extra scope `aws.cognito.signin.user.admin` (the holder's own step-up sign-in needs it for `VerifyUserAttribute`; the app asks for it only on `/account/email`). Then, once the pool exists, adds a **second** inline policy `<run name>-invitations` to the host role: exactly the **eight** actions `AdminCreateUser`, `AdminGetUser`, `AdminDeleteUser`, `AdminDisableUser`, `AdminEnableUser`, `AdminResetUserPassword`, `AdminUpdateUserAttributes` and `AdminUserGlobalSignOut` on **that pool's ARN only** (no wildcard; no `AdminSetUserPassword`; `VerifyUserAttribute` needs no IAM right because the holder calls it with their own token). The S3 and Bedrock policy is not touched. |
| first Admin (**real email, required**) | The Administrator is created with **your real address** (marked verified) and Cognito itself emails the temporary password, valid `INVITATION_VALIDITY_DAYS` day(s). The address is passed to `AdminCreateUser` in a **private JSON input file** (`private/create-admin.json`, mode 600, deleted at once and again on any exit) and never as a command-line argument. **No password is generated, set, written or printed by any script.** The address is shape-checked at launch and refused if it is a reserved or example domain (`.invalid`, `.test`, `.example`, `.local`, `example.com/net/org`, `localhost`). It is **not** stored in `state.env`, `run.env` or any log: the launch records only the fact that a real address was chosen, `20-cognito.sh` needs it given again (and refuses a missing address or one given for a run that was launched without it), and it travels only inside the private `secrets/cognito.env` that the host reads once for `provision-admin` (as `APP_HOSTED_OPERATOR_ADMIN_EMAIL`) and deletes. The user's recorded label is `bootstrap-admin` and its `sub` is what teardown uses. Sign in with the emailed password, choose your own at the first sign-in, and the Admin is linked by `sub` exactly as before. |
| Payroll Officer | **No operator-made Officer.** `25-accounts.sh` creates no user, there is no `officer.env` and the `link-officer` stage is not used. The Admin adds the Officer in the Employees screen with an inbox you control and presses **Send invitation** (the app's Officer invitation); suspension, reinstatement, password reset and verified email change then work for the Officer exactly as for an Employee. |
| Employee | **No Cognito user is made by a script.** The Admin adds the rehearsal Employee in the Employees screen with an address of **an inbox you control**, then sends the invitation from the Employee record. |
| `40-stages.sh provision` | Writes `APP_HOSTED_INVITATIONS_ENABLED=true`, `..._USER_POOL_ID` (the pool behind this run's issuer), `..._REGION` and `..._VALIDITY=P<days>D` into the stack's env file. The app refuses to start if the pool is not the issuer's pool. With the opt-in off, none of these is written and the feature stays off. |
| `90-teardown.sh` | Deletes the Admin and Officer users by their recorded `sub`, any domain attached to the pool (if the domain prefix never reached the state file it asks Cognito which domain the pool has and deletes that one first, because a pool cannot be deleted while a domain is attached), then the pool, the invitation policy (by its derived name, so also after a partial launch) and the role. |

**Limits to know.** Cognito's default email sender is rate-limited and its messages may land in spam. The Administrator is a real inbox you control and the Officer and Employees are invited by the app, so every account can receive recovery, invitation and email-change mail. Revocation is final (`docs/hosted-employee-invitations.md`). The invitation expiry shown in the app and the pool's temporary-password validity are the same number of days by construction; if you edit either by hand they can drift.

**Offline checks (no AWS, no email):** `bash ops/hosted-demo/tests/test-invitations-offline.sh` (also run by `run-all.sh`). It covers the default, the opt-in validation, the pool settings, the exact IAM document, the configuration handoff and teardown after partial launches.

**Owner-run live checklist** (one disposable run; record each result without addresses, subjects or codes):

1. **Launch** with `EMPLOYEE_INVITATIONS=yes ADMIN_EMAIL=<your inbox>`, run `20-cognito.sh`, `25-accounts.sh`, the certificate and `40-stages.sh all`. Check in the console that the host role has **two** inline policies and that the second names only this pool's ARN and the eight actions listed above, and that the pool's attribute-update setting requires verification for `email`.
2. **Email delivery.** As the Admin add the Employee (your own inbox), press **Send invitation**. The message arrives, names the demo site and carries a temporary password. The panel shows **Invitation pending**.
3. **First password setup.** Sign in as the Employee with the emailed address and temporary password; Cognito asks for a new password; choose one. The Employee lands in the app; the Admin's panel now shows **Active** and a first-signed-in time.
4. **Recovery.** Sign out; on the Cognito sign-in page choose **Forgot your password?**; the code arrives at the same inbox; set a new password; sign in again as the **same** Employee (same name and payslips, no second account). **If an Admin started the reset first ("Send password reset"), expect two emails: count them and record whether the first code still works.** That is not yet verified; the app only tells people to use the newest email.
5. **Resend.** Add a second Employee (another inbox of yours), send the invitation, then **Resend invitation**. One account exists in the pool for that address, the newest email works, and the app shows the attempt count increase.
6. **Cancellation.** For a pending third Employee, press **Cancel invitation**, then confirm in the console that the unused Cognito user is gone and the old email's temporary password no longer signs in; send a new invitation to a corrected address.
7. **Existing account fails closed.** Create a user for another Employee's address by hand in the console, then press **Send invitation** for that Employee: the app reports that an account already exists, sends nothing and does not touch it.
8. **Revocation.** Revoke the active Employee while signed in: the next click returns to the sign-in page and signing in again is refused.
9. **Lifecycle (live).** Real-email run: sign in as the Administrator with the emailed temporary password and set your own; invite the Payroll Officer (an inbox you control) and sign in as the Officer; **suspend** the Officer (their next click ends, signing in is refused, the Cognito user shows *Disabled*), **reinstate** (they can sign in again), **reset password** (a code arrives, the same account results). **Verified email change:** the Employee starts it from `/account/email`, the code goes to the NEW address only, the old address keeps working until it is confirmed, the step-up sign-in works with the extra scope, and a wrong code changes nothing. Confirm an Admin can start but not complete a change. Record each result without addresses, subjects or codes.
10. **Teardown.** `90-teardown.sh <run>` then `95-verify-gone.sh <run>`: the pool, its users and **both** inline policies are gone. Check the cost report for Cognito and email after the run.

**Expiry is a separate live check, not part of this rehearsal.** Cognito's temporary-password validity is a whole number of days with a minimum of **one day**, while a demo run lives at most 24 hours (the teardown deadline) and its rehearsal clock moves only the app's clock, never Cognito's. So a real expiry (the emailed password stops working, the panel shows **Invitation expired**, a resend works) cannot be observed inside a short rehearsal. Treat it as its own verification: a run that is deliberately kept past one full day (with its cost decided beforehand) or a separate test pool. Until then the app's expired display and resend are proven only against its own clock in the automated tests, and Cognito's side of expiry is **unverified**.

**Still unverified until you do this:** that RESEND on an existing email-pool user (which takes the sign-in **address** as `Username`; the subject is rejected with `InvalidParameterException`, seen live, so earlier text that assumed otherwise was an unconfirmed assumption) restarts the validity and delivers a new temporary password (the recovery section above), that Cognito accepts the subject as the administrator username in an email-sign-in pool for the admin calls (get, resend, disable, enable, reset, global sign-out, attribute update), that `AdminUpdateUserAttributes` on `email` really leaves the old address in force and sends the code only to the new one under `AttributesRequireVerificationBeforeUpdate`, that the access token from a sign-in with `aws.cognito.signin.user.admin` is accepted by `VerifyUserAttribute`, that `AdminResetUserPassword` mails the verified address, that the `--user-attribute-update-settings` and `--desired-delivery-mediums` flags are accepted as written by the installed CLI, that the real-email Administrator's emailed temporary password signs in and forces a new password, that the invitation template and email limits behave as described, that the instance role reaches the backend container through IMDSv2 with hop limit 2, and every step above.

### Initial Administrator invitation: recovery (expired or undelivered)

The Administrator's temporary password is emailed by Cognito once, when `20-cognito.sh` runs, and is valid `INVITATION_VALIDITY_DAYS` day(s). If you cannot sign in with it, find which case applies, then use the matching step. **Do not paste the address, the subject or the temporary password anywhere, and delete every input file below as soon as you have used it.** Everything here is within the run's own pool; nothing needs the application to be running, because the Administrator's application link is bound by `sub` and is not affected.

1. **Nothing arrived.** Wait a few minutes; check spam and any filter; Cognito's default sender is rate-limited and may be delayed. Confirm the address in your launch command was spelled correctly (the scripts never print it back). If it was **wrong**, go to step 4.
2. **It arrived but has expired** (older than the validity window) or **was lost**, and you have **not** signed in yet: ask Cognito to send the invitation again, which issues a new temporary password and restarts the validity. **Live Cognito rejects a resend whose `Username` is the subject (`InvalidParameterException`) and accepts the account's sign-in address.** Earlier versions of this page and of the harness assumed the subject was accepted; that was never confirmed live, and the first live attempt showed it is not. The address therefore goes in the call, so check **before sending** that it belongs to the pending account. Read `ADMIN_SUB` and `ADMIN_EMAIL` from the local `.local/hosted-demo/<run id>/private/cognito.env` (the only place the address is kept) and `UserPoolId` from `state.env` (`COGNITO_POOL_ID`). Keep every file below **outside the repository**, never put the address on a command line, and delete each file at once (delete the file as soon as the call returns):
   1. **Subject, status, verified.** `aws cognito-idp admin-get-user --user-pool-id <pool id> --username <ADMIN_SUB> --region ap-southeast-1 --query "[UserStatus,UserAttributes[?Name=='email_verified'].Value|[0],UserAttributes[?Name=='sub'].Value|[0]]" --output text` must print `FORCE_CHANGE_PASSWORD`, `true` and `ADMIN_SUB`. Anything else: stop (a confirmed account needs step 3, an unverified one is not trusted as a destination).
   2. **The address maps to the same pending subject.** Put `{"UserPoolId":"<pool id>","Username":"<the sign-in address>"}` in a private file and run `aws cognito-idp admin-get-user --cli-input-json file://<that file> --region ap-southeast-1 --query "[UserStatus,UserAttributes[?Name=='sub'].Value|[0]]" --output text`: it must print `FORCE_CHANGE_PASSWORD` and `ADMIN_SUB`. Anything else: stop; nothing was sent.
   3. **Resend.** In a private file put

      ```
      {"UserPoolId":"<pool id>","Username":"<the sign-in address>","MessageAction":"RESEND","DesiredDeliveryMediums":["EMAIL"]}
      ```

      and run `aws cognito-idp admin-create-user --cli-input-json file://<that file> --region ap-southeast-1 --query "User.Attributes[?Name=='sub'].Value | [0]" --output text`. The `sub` it prints **must equal `ADMIN_SUB`**; if it differs, stop and tear down. Do not put the subject in `Username`: it is rejected. The old temporary password stops working.
3. **You already signed in and set a password, then lost it.** The invitation is no longer pending, so a resend is refused. Use **Forgot your password?** on the sign-in page: the code goes to the verified address and you land on the same account.
4. **The address was wrong, or the resend does not arrive within a few minutes, or the invitation cannot be recovered.** The cleanest fix inside a 24-hour demo is to **start over**: `bash ops/hosted-demo/90-teardown.sh <run id>`, `bash ops/hosted-demo/95-verify-gone.sh <run id>`, then launch again with the correct `ADMIN_EMAIL`. (Correcting the address in place with `admin-update-user-attributes` plus a resend is possible but is not scripted or tested here, and the application's stored Administrator address would then differ from the pool's until the run is rebuilt.)
5. **Never** recover by creating a second Administrator by hand or by setting a permanent password with `admin-set-user-password`: the scripts and IAM grant do not support either, and the application would see an unlinked account.

Record in the live checklist which of these paths you used.

### Preflight: review the whole sign-in flow before any paid verification window (required)

Every fresh pool now gets the Payroll Insight style for Cognito's managed login automatically (`20-cognito.sh`, from `ops/hosted-demo/branding/`, with the colours taken from the app's own `frontend/src/styles.css` tokens). The launch reads the style back and **stops** if Cognito reports its own default theme or any checked setting differs; the offline suite (`tests/test-branding-offline.sh`) proves that stop. That proves the style was applied, not that it looks right. So **before starting the next paid verification window**, someone must look at the full flow, on **desktop and mobile**, in **light and dark** (four combinations; Cognito follows the browser setting, the app's own toggle is separate):

1. The app's `/login` page: the button and the two help lines (first time with the temporary password; forgot your password).
2. Cognito sign-in (email and password, the button, the "Forgot your password?" link).
3. First-time password setup: sign in with a temporary password and reach the "set a new password" page, including an error (a password that is too short).
4. Every step of recovery: "Forgot your password?", the email entry page, the code page (code from the email), the new-password page, the error states (wrong code), and the return to the app.
5. The invitation and recovery emails are plain text (Cognito's default email): check the wording only.

Pass means: the Payroll Insight wordmark and colours, readable text and visible focus in all four combinations, nothing clipped on a phone width, and no screen left in AWS's default look. Anything still in the default look is a failed preflight: fix it before the window, do not start the window with it.

**Cognito's actual appearance is UNVERIFIED.** Nothing in this repository has rendered a Cognito managed-login page: the offline checks prove which settings were sent and read back, not how the pages look. The branding settings were checked only against the sample in AWS's API reference (`branding/aws-documented-paths.txt`), which is how the four unsupported `components.alert.*.defaults` settings were found and removed. The managed-login pages exist only on a live pool, so this review needs a **separate preview** of the style on a pool that is not a verification run. The **Cognito-only preview** below is that separate preview (`preview-cognito.sh`; it has not been run yet), and **a full launch of the demo stack is not a substitute for it**: do not start a paid window to find out how the pages look. Until the preview has been done and reviewed, treat the Cognito pages as unreviewed, and do not mark this preflight passed. The first live apply may still be rejected or partly ignored because the schema is a Cognito "document" that cannot be checked offline; the read-back reports exactly which setting, and the fix is in `branding/settings.json`, `branding/checks.tsv` and `branding/aws-documented-paths.txt` (keep them in step; the offline suite enforces it).
> **Correction 2026-12-21 (the text around it is kept as written at the time):** the earlier Cognito managed-login appearance **was visually checked** during the 2026-12-20 rehearsal (the visual QA record). That check covered the look at that time. The application has since been redesigned, while Cognito retained its earlier managed-login branding. Their combined appearance remains **unverified**: the redesigned application and that branding have not been reverified together.


Known limits: the app's own light/dark toggle cannot reach Cognito's pages (they follow the browser); the font on Cognito's pages is Cognito's own; the pages are Cognito's managed login, so the layout is theirs with Payroll Insight's colours, logo and corner radius.

### Cognito-only preview (owner-run: no EC2, RDS, host name or certificate)

Creates a throwaway Cognito pool with the **committed** branding so you can look at Cognito's own pages: sign-in, first-time password setup and every step of recovery. It makes Cognito calls only (plus the account check) and creates the same kinds of Cognito resources the launch does (USD 0 within the free tier per the plan's section 7). Cognito sends **no email by itself**; the one email is the recovery code, sent to your own inbox when you press "Forgot your password?". The Admin and Officer accounts, the invitation email and the app's callback are not part of it (they are exercised in the real run).

Inputs: `EXPECTED_ACCOUNT_ID` (12 digits; the credentials must reach that account), and `PREVIEW_EMAIL`, an inbox **you can read** (`example.*` and `.invalid` addresses are refused: the code would never arrive). Region is pinned to `ap-southeast-1`.

1. **Committed checkout.** `git status` is clean on the branch that holds the branding commit. Optional, no AWS: `bash ops/hosted-demo/tests/test-preview-offline.sh`.
2. **Create.** `PREVIEW_EMAIL=you@your-inbox.example EXPECTED_ACCOUNT_ID=<12 digits> bash ops/hosted-demo/preview-cognito.sh`, then answer `YES`. Expect `branding verified: <n> settings read back`. **If it stops** (it says Cognito reports its own default theme, or names a setting it dropped or changed): note the message and run the teardown below; the fix is in `branding/` (see the Preflight). Note the preview id it prints (`pYYMMDDHHMM-xxxxxx`).
3. **Sign-in page.** Open the printed address in a private window. Review it on desktop and at phone width (browser device mode, 320 and 390 px), in light and in dark (Cognito follows the browser/OS setting). Check the wordmark, colours, the button and the "Forgot your password?" link.
4. **First-time password.** Sign in as `PREVIEW_EMAIL` with the temporary password in `.local/hosted-demo/preview-<id>/private/temp-password.txt` (open it locally; do not paste it anywhere). You should land on the set-a-new-password page: try a too-short password to see the error, then set a real one (12+ characters, upper, lower, digit). The sign-in then ends on `http://localhost/preview-callback?code=...`, **a page that will not load: expected**.
5. **Recovery.** Open the printed address again in a private window, choose "Forgot your password?", enter `PREVIEW_EMAIL`, wait for the code email (default sender; check spam; it can take a minute), try a wrong code once to see the error, then the right code and a new password. It ends on the same callback address.
6. **Record.** Repeat the pages of steps 3-5 in all four combinations (desktop/mobile x light/dark), keep screenshots **outside the repository**, and judge them against the pass criteria in the Preflight above. Anything still in AWS's default look is a failure.
7. **Teardown, always.** `bash ops/hosted-demo/preview-cognito-teardown.sh <preview id>`. It first asks Cognito for the pool's name and stops, deleting nothing, unless the name is exactly this preview's (also when the id came from the local state file, and if that lookup fails). It then deletes the domain (a pool cannot be deleted while it has one), then the branding, app client, user and pool, checks each is gone (including a domain it had to discover, which it records before deleting so a retry still verifies it), and only then deletes the local temporary-password file. Re-run it until it prints `preview teardown complete`; it is safe after a partial or interrupted creation. Then confirm in the Cognito console that no pool named `hrp-demo-preview-*` remains, and close the private windows.

Still unverified after this preview, by design: the app's own callback and first-sign-in link (real run), the invitation email, and Cognito's behaviour when the temporary password expires (a separate check on a pool kept past one day).

### Cognito-only account verification (owner-run: no EC2, RDS, host name or certificate; run live: v2612200441-48bee5 recorded the Q4 failure, v2612200545-c18d46 passed after the fix)

Answers the ten questions of the "Cognito-only verification plan" in `docs/hosted-account-management.md` (on the `feat/employee-invitations` branch) against a throwaway pool, so that the lifecycle is not first tried on a paid hosted run: real-email bootstrap, invitation and resend, verified login-email change, duplicate-address rejection, step-up OAuth, suspension, reinstatement, password recovery and token revocation. It makes Cognito calls only (plus the account check) and **does not repeat the visual preview** above: it uses Cognito's own provided style so that managed login v2 works. It is tested offline against stand-ins (`bash ops/hosted-demo/tests/test-verify-accounts-offline.sh`) and was **run live twice** (results in `docs/hosted-account-lifecycle-contract.md` section 9). The full run `v2612200441-48bee5` recorded the original Q4 failure (Cognito accepts an email-change request for an address another account holds); the Q4 and `email-change-start` address lookups were implemented **after** it, and the targeted run `v2612200545-c18d46` at commit `b409d12` passed (47 PASS, 0 FAIL, Q4 and the free-address lookup included), then was torn down with the private files deleted. Checks outside that targeted run (Q5 to Q8) were last proven live by the full run.

**Same settings as the deployment.** The pool and the confidential app client come from `pool-lib.sh`, the functions `20-cognito.sh` uses for an invitations launch (email sign-in, admin-create-only, verified-email recovery, verify-before-update for email, `openid aws.cognito.signin.user.admin`, 5/5/60-minute tokens, revocation on). After creating them the script reads the settings back and stops on any difference, so a verification result applies to the real launch.

Inputs: `EXPECTED_ACCOUNT_ID` (12 digits), `VERIFY_ADMIN_EMAIL` and `VERIFY_MEMBER_EMAIL`: two different real mailboxes you can read (the same validation as `ADMIN_EMAIL`: lower-cased, at most 254 characters, local part 1 to 64 and domain 1 to 185 characters as in the backend; reserved and `example.*` domains and addresses already containing `+` are refused). Optional `VERIFY_PORT` (loopback callback port, default 8765, 1024 or above). Cognito's default sender is rate-limited; the whole plan sends about ten emails.

1. **Create.** `EXPECTED_ACCOUNT_ID=<12 digits> VERIFY_ADMIN_EMAIL=... VERIFY_MEMBER_EMAIL=... bash ops/hosted-demo/verify-accounts.sh create`, then answer `YES`. It prints the verify id and emails the Administrator's temporary password. **Run the teardown (step 7) even if a later step fails.**
2. **Bootstrap.** `check <id> bootstrap` (before the first sign-in: status, verified address, invitation email), then `login <id> admin`: open the printed address in a **private browser window**, sign in with the temporary password and choose a new one. The browser lands on a page served by the script on `localhost:<port>`; the code never appears on the page, and a callback with a wrong `state` is rejected. Run `check <id> bootstrap` again (now CONFIRMED).
3. **Invitation.** `check <id> invite` (creates the member as the application does, RESEND with the account's own address, read back by its subject and compared; the subject is not accepted as the username), `login <id> member` (first sign-in), `check <id> invite` again.
4. **Provider rules.** `check <id> duplicates` (Q4: live Cognito **accepts** an email-change request for an address another account holds, so the check performs the application's own lookup of the held address and sends **no** duplicate update; add `VERIFY_RAW_DUPLICATE_UPDATE=1` only to re-observe Cognito's raw behaviour, which mails a code to the held address; the original live failure and the recorded results are in `docs/hosted-account-lifecycle-contract.md` sections 8 and 9) and `check <id> plus` (Q7; also names the default sender and its limit).
5. **Verified email change.** `check <id> email-change-start` (Q1: the update must stay pending and the old address stay in force; the control shows an ordinary token cannot verify), `login <id> member --step-up` (Q2 and Q9: the address carries `prompt=login`, a `nonce` and both scopes, exactly as the application's step-up does; use the **same private window** as your earlier sign-in so that a session already exists and you can see the page ask for the password again. The ID token must carry the nonce sent, this client as its only audience, this pool as issuer, the recorded subject and an `auth_time` no earlier than the moment the sign-in began (the backend's rule, 60 s tolerance); the access token must carry `aws.cognito.signin.user.admin`. Any failure deletes that sign-in's tokens), read the code Cognito sent to the **new** address, then `VERIFY_CODE_FILE=<private file holding the code> check <id> email-change-confirm` (a wrong code is tried first, then the real one; without the variable the code is read from a hidden prompt). `login <id> member` again shows the new address in the ID token.
6. **Suspension, recovery, revocation.** Each check that invalidates a token needs its **own fresh step-up sign-in made just before it** (access tokens last 5 minutes, and Cognito's `GetUser`, which the harness uses to prove a token works, needs the step-up scope; an ordinary sign-in is refused). Run `login <id> member --step-up` then `check <id> suspend` straight away; each of these checks first proves the access token (GetUser) and the refresh token both **work**, and stops without invalidating anything if either does not. Then `check <id> reinstate` (Q5), `check <id> reset` (Q6: confirmed member, no verified email, pending member), then `login <id> member --step-up` and `check <id> revoke-endpoint` (Q10), and `login <id> member --step-up` and `check <id> global-signout` (Q8). `report <id>` maps every outcome to the ten questions (Q9: `prompt=login` and `auth_time`; Q10: revoking the refresh token, and `VerifyUserAttribute` with a token issued alongside a refresh token); `status <id>` shows what exists (pool, client, which accounts and token files are present) without printing any subject identifier or value. Questions that need your eyes (did the email arrive, did the old address stop working) are asked in the terminal; for unattended runs put `key=y|n` lines in `VERIFY_OBSERVATIONS_FILE`. A "no" is recorded as a FAIL.
7. **Teardown, always.** `bash ops/hosted-demo/verify-accounts-teardown.sh <id>`. It first asks Cognito for the pool's name and stops, deleting nothing, unless the name is exactly this run's, then deletes both known users by subject, the domain, the branding, the app client and the pool, and checks that the pool (by id and by name) and the domain are gone. Only after that passes does it delete the private directory; otherwise it exits non-zero and keeps it, so re-run it until it passes. The report (outcomes and error classes only) is kept.

Secrets: the client secret, every token, authorization code and emailed code live only in `.local/hosted-demo/verify-<id>/private/` (directory 700, files 600). They are never printed, never on a command line and never in the report; calls that carry them use a JSON input file or a curl config file that is deleted at once. Tokens are removed when a check uses them to prove revocation and by the teardown. The report holds no address, subject, token or code. Close the private windows afterwards.

Not verified by this harness: the app's own callback and invitation links (a real run), the email wording of the application, and Cognito behaviour after the one-day temporary-password expiry (a separate check on a pool kept past one day).

## 25. Verification ledger (moved to the top of this page)
The ledger is now directly below the status block at the top of this page, so that the current state is read before the long run history. Other documents that cite "runbook section 25" mean that ledger.

## 26. Launch checklist, manual test order and screenshot handoff
For one walkthrough with both AI features. Nothing here has been run on AWS as a whole. Payroll supports 2026 only, so from 2027 the run **must** use the rehearsal clock (sections 20 and 12); a public-domain launch cannot create a Paid 2026 month. Build from a checkout that has both the review planner switch and the sign-out changes. Credentials, account ids and subjects stay in the run's private files: never copy them into notes, chats or screenshots.

### Settings (Git Bash)
```bash
export EXPECTED_ACCOUNT_ID=<12-digit account id>
export DEMO_HOST=hr-demo.test CERT_METHOD=local-ca
export CERT_DIR="$HOME/hrp-demo-ca/leaf" LOCAL_CA_CERT="$HOME/hrp-demo-ca/ca/ca.pem"
export ALLOWED_HTTPS_CIDR=<your public IP>/32
export DEMO_DEADLINE_UTC=<YYYY-MM-DDTHH:MM:SSZ, 1 to 24 hours ahead>
export COMPOSE_VERSION=<reviewed release> COMPOSE_SHA256=<its 64-hex SHA-256>
export REHEARSAL=yes DOCUMENTS_WORKER=yes
export EXPLANATIONS=bedrock-mantle HRPAYROLL_REVIEW_PLANNER_ENABLED=true
```
Optional: `BEDROCK_REGION` (default `eu-west-2`), `BEDROCK_MODEL_ID` (default `openai.gpt-oss-20b`).

### Launch, in order (from `ops/hosted-demo/`)
1. `bash 05-build-images.sh`
2. `bash local-ca.sh init "$HOME/hrp-demo-ca"` (a new directory if the CA is over 14 days old), then `bash local-ca.sh issue "$HOME/hrp-demo-ca"`
3. `bash 10-launch.sh`, then `bash local-ca.sh commands "$HOME/hrp-demo-ca" <run>` and apply the hosts entry and CA trust it prints
4. `bash 20-cognito.sh <run>`, `bash 25-accounts.sh <run>`, `bash 30-certificate.sh <run>`
5. `REHEARSAL_TARGET=2026-01-30T19:00:00+08:00 bash 40-stages.sh <run> all`, then `bash 50-smoke.sh <run>`

### Accounts (section 18)
1. Sign in as `demo-admin`. In **Add employee**, create the Payroll Officer and one Employee, each joined before 2026, salary at most RM4,000, with an `example.invalid` login email.
2. `bash 40-stages.sh <run> link-officer`
3. `EMPLOYEE_NO=<number> bash 40-stages.sh <run> employee-account` prints the Employee's application account id.
4. **Link the Employee (section 18, step 5).** In the signed-in Admin tab, run this in the browser console. Take the account id from step 3 and the subject from `private/employee-sub.txt`. Expect `201`.

```js
const me = await fetch('/api/auth/me').then(r => r.json());
const bound = { 'Content-Type': 'application/json', 'X-XSRF-TOKEN': me.csrfToken, 'X-Expected-Account': me.userId };
await fetch('/api/identity-links', { method: 'POST', credentials: 'same-origin',
  headers: bound,
  body: JSON.stringify({ userId: '<account id from step 3>', subject: '<employee subject>' }) }).then(r => r.status);
```
5. Sign in as the Officer and as the Employee with the usernames and passwords from the private files.

### Manual test order
Set the year to **2026** on **Holidays**, **My leave** and **Leave entitlements**; they open on the current year.

1. Admin sign-in and sign-out (before the accounts steps is fine).
2. Company payroll: employer name, Selangor, forfeiture "does not apply".
3. Holidays: 5 mandatory and 6 selected (section 23), then mark 2026 Complete. Do this before any payroll.
4. The accounts steps above, then each role's menu.
5. Employee records and declarations, then leave entitlements.
6. Leave request and approval, overtime and approval, substitute days, Calculator, profile, notifications, an access-denied page.
7. **January:** prepare, calculate, month-end declarations, submit (Officer); approve and record payment (Admin); payslip PDF (Employee and Officer).
8. Only after January is Paid: `REHEARSAL_TARGET=2026-02-27T19:00:00+08:00 bash 40-stages.sh <run> rehearsal-clock`
9. Add approved February overtime for the Employee, so that net pay rises, then take **February** to Paid.
10. Compare January and February, then check **AI Payroll Review** (both languages) and **Explain my pay** as in section 21. Keep January's payslip unasked as a spare: a fallback is permanent for a payslip.

Each payment window closes about 29 hours after its clock target is set, and the clock marker lasts at most 24 hours.

### Screenshot handoff (paste only after your own testing is finished)
> I have finished testing run `<run>` at `https://hr-demo.test` and it is still up. Capture viewport screenshots only; I will sign in for each role. Do not create, approve, pay or change records, and do not request new explanations. Capture company payroll, holidays, employees, leave, overtime, the calculator, the February run, the comparison, the payslip, Explain my pay, and AI Payroll Review in both languages (asking those two questions is allowed). Use fictional names only, leave out the address bar, email addresses and any identifier, save the files locally and list anything that looks wrong. Do not deploy or tear down.

Take them before the clock marker expires and before teardown. Hosted mode shows no synthetic-data notice, so caption published images as synthetic.

### Teardown
`bash 90-teardown.sh <run>`, then `bash 95-verify-gone.sh <run>`. Remove the hosts entry and CA trust, then `bash local-ca.sh wipe "$HOME/hrp-demo-ca" --yes`.
