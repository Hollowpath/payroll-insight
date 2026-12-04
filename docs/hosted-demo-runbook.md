# Hosted demo runbook: owner-run launch, smoke test, backup, restore check, teardown

Synthetic data only. Scope and costs: [hosted-demo-launch-plan.md](hosted-demo-launch-plan.md). Every script lives in `ops/hosted-demo/`. **Status: the scripts passed offline checks
against a stand-in AWS CLI (section 11). None has run against AWS.** The owner runs every AWS-touching step; credentials stay in the owner's shell profile, never on a command line.

## 1. Inputs (all explicit; nothing is guessed)
| Input | Meaning | Refused when |
|---|---|---|
| `DEMO_HOST` | public name, e.g. `hr-demo.example.org` (you must be able to create its A record) | not a DNS name, or an IP address |
| `ALLOWED_HTTPS_CIDR` | the only source allowed to reach TCP 443, e.g. `203.0.113.7/32` | malformed; `0.0.0.0/0` unless `ALLOW_OPEN_HTTPS=yes` |
| `DEMO_DEADLINE_UTC` | absolute teardown deadline, `YYYY-MM-DDTHH:MM:SSZ` | under 1 h away, over `DEMO_MAX_LIFETIME_HOURS` (default **24**, proposed), or estimate over **USD 3** (proposed ceiling) |
| `CERT_METHOD` | `dns01-file` (recommended with a restricted CIDR) or `http01` | missing; `dns01-file` needs `CERT_DIR`; `http01` needs `ACME_EMAIL`, `CERTBOT_IMAGE`, `ALLOW_PORT80_WINDOW=yes` |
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

## 3. Hostname and certificate with restricted ingress (the DNS validation path)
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

## 11. What ran and what did not
Ran offline: `bash ops/hosted-demo/tests/run-all.sh` (syntax; input, certificate and payslip checks with real openssl certificates; launch, partial-failure, certificate, Cognito, stage-gate, backup and teardown scenarios against `tests/fake-aws.sh`; the rehearsal create-order suite after the shared-library edits).
**Unverified:** every script against real AWS; the host stages (`host-stages.sh`) were only syntax- and order-checked; Compose on Amazon Linux 2023 and the pin download; certbot and Let's Encrypt; memory on t3.small; Docker Hub pulls; live Cognito behaviour; the payslip checks against a real restore; billing.
