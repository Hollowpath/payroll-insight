# Bedrock-backed "Explain my pay" (optional, off by default)

Status: the PostgreSQL-backed asynchronous flow (POST queues, a worker calls the provider, GET and polling read the saved result) is implemented
and tested offline with a fake provider. The owner observed one live API smoke test of it on 2026-12-09 (see
[London, Mantle, asynchronous flow](#london-mantle-asynchronous-flow-2026-12-09)); **browser verification of the async flow is still outstanding.** The provider seam itself was implemented earlier and tested offline with a fake Bedrock client. Live Nova Micro Runtime attempts failed in Sydney (2026-12-05, HTTP 429
`ThrottlingException`) and London (2026-12-06, HTTP 403 `AccessDeniedException`). The owner then observed one successful end-to-end smoke test
on 2026-12-09 using the opt-in Mantle API with `openai.gpt-oss-20b` in `eu-west-2` (see
[Latest recorded live attempts](#latest-recorded-live-attempts)). The cause of the London Nova Micro 403 is unknown and an AWS Support case is
pending. **Nova Micro Runtime live output remains unverified, and billing is unconfirmed for every live attempt.** Bedrock is **off by default**. Live calls, model
activation and spending are the owner's decisions.

## What it does
"Explain my pay" has a provider seam. With no provider (the default) the answer is the saved breakdown, labelled
"Sample explanation — no AI model called." With the Bedrock provider enabled, the model is asked only to **choose** which approved statement types
apply and which evidence ids support each. The server validates every id and type again, requires each statement's headline figure
(`total.gross`, `total.deductions` or `total.net`), renders the sentences and amounts from the caller's saved payslip, and resolves the links.
The model never supplies text, amounts or links. The caller's own paid payslip is authorized before anything is queued or read.

## The asynchronous flow (POST, worker, GET and polling)
The saved breakdown is always shown immediately. The explanation is a job, stored in PostgreSQL in `payslip_explanation` (migration V19): one
durable record per run, employee and approved revision. It is independent of `payslip_document` and the PDF queue, so it works while the PDF is
still pending, but it reuses the PDF queue's lease pattern (`FOR UPDATE SKIP LOCKED`, `lease_until`, a private `lease_token`).

| Step | What happens |
|---|---|
| `POST /api/me/payslips/{runId}/explanation` | Authorizes (the same neutral 404 for an unknown, unpaid, other employee's or no-result run; 403 for the Admin) and then inserts the record with `on conflict do nothing`. **202** with `jobState=QUEUED` while queued; **200** with the saved result once finished. A repeat or concurrent POST never queues a second record. No request body and no idempotency header are needed. In hosted mode it needs the configured Origin (or Referer) and the session-bound `X-XSRF-TOKEN` like every POST (`HostedSessionFilter`). |
| Worker (`PayslipExplanationWorker`) | Claims a due record under a lease and persists `attempt_marked_at` in one short transaction. With **no transaction open** it asks the provider once. In a second short transaction under the same lease it stores the result: the **validated choices only** (approved types and evidence ids) as `SUCCEEDED`, or `FALLBACK` for a provider failure or any rejected answer. Both are terminal. |
| Recovery | A worker that claims a record whose lease expired and finds the marker but no result finishes it as `FALLBACK` (`last_error_code=ATTEMPT_UNFINISHED`) **without calling the provider again**: one provider call per record, ever. A late worker whose lease was reclaimed is refused (`LEASE_LOST`) and writes nothing. Failures before any provider call (a database error) retry with backoff and fall back after 5 attempts (`RETRIES_EXHAUSTED`). |
| `GET /api/me/payslips/{runId}/explanation` | Reads only; it **never calls a provider**. It returns the saved breakdown, `jobState` and, for `SUCCEEDED`, statements rendered from the approved payslip each time it is read (the stored choices are validated again). |
| Page | Shows the breakdown at once, offers **Get an AI-assisted explanation** when `NOT_REQUESTED`, then polls the GET every 2 s, at most 30 times (one minute), and stops with a "check again" control. The result is saved on the server, so an employee who leaves and returns sees it with no further request. |

`jobState` values: `UNAVAILABLE` (the worker or the provider is disabled: nothing is accepted or queued, no button is shown, and the answer is the
default sample), `NOT_REQUESTED`, `QUEUED`, `SUCCEEDED`, `FALLBACK`. A finished record is shown whatever the settings are now; a queued record that
nobody can process reports `UNAVAILABLE`. Nothing here uses SQS or RAG.

## Labels (the `sample` field of the response)
| Case | Label |
|---|---|
| No provider, or the provider could not even be obtained | Sample explanation — no AI model called. |
| Accepted Bedrock output | AI-assisted explanation — an Amazon Bedrock model chose which saved figures to show. The wording, amounts and links come from your saved payslip, not from the model. |
| Saved breakdown after a Bedrock attempt (timeout, service error, malformed, oversized or rejected output) | Saved breakdown — an Amazon Bedrock explanation was attempted but not used. |

## Settings (`hrpayroll.explanation.worker.*` and `hrpayroll.explanation.bedrock.*`)
**Both** `hrpayroll.explanation.worker.enabled` (default `false`; environment `HRPAYROLL_EXPLANATION_WORKER_ENABLED`) and
`hrpayroll.explanation.bedrock.enabled` must be `true` before the application accepts a job. Either one off gives `UNAVAILABLE`. The worker
also has `interval-ms` (3000) and `initial-delay-ms` (5000). It is separate from the PDF worker (`hrpayroll.documents.worker.enabled`) and runs in
the same application process, so a second replica would also process jobs safely (the lease keeps one owner per record).

Bedrock settings:
`enabled` (default `false`), `region` and `model-id` (no defaults: enabling without both stops startup), `timeout` (8s), `max-response-bytes` (4096),
`max-output-tokens` (300), `max-concurrent` (4). Credentials come from the AWS SDK default provider chain, never from application settings.

`api` (default `converse`) selects the transport. `converse` is the existing Bedrock Runtime Converse call (Nova). `mantle` is opt-in: one
SigV4-signed (service `bedrock-mantle`) POST of a chat completion to `https://bedrock-mantle.<region>.api.aws/v1/chat/completions`, with the same
credential chain, no retries, the same timeout, the token cap and a capped response body. It is accepted only for one choice with
`finish_reason=stop` and a non-blank final `message.content` (any reasoning field is ignored); everything else falls back to the saved breakdown.
Example: `region=eu-west-2`, `model-id=openai.gpt-oss-20b`, `api=mantle`. Live inference stays off unless `enabled=true`.

CLI profiles authenticated with `aws login` are supported: the `signin` module is on the runtime classpath, so the default chain can use
those login credentials (set `AWS_PROFILE`, or use the default profile). Nothing in the application stores or logs credentials.

## Bounds and failure handling
A hard in-process deadline applies even if the client hangs (the SDK call timeout is set too); the reply is capped in bytes and must be exactly
`{"choices":[{"type":...,"evidenceIds":[...]}]}`; concurrent calls are limited, and a busy provider falls back immediately. Every failure gives the saved
breakdown with no partial provider output. Request and response bodies are never logged. A failed attempt logs one line with a fixed failure category (local credential resolution failure
vs credentials refused by AWS, timeout, throttling, other service error, incomplete response, invalid response JSON, rejected evidence) and, only for a
service response, the numeric HTTP status, an AWS error code from a fixed allowlist and a validated request ID. Exception messages, headers,
prompts, replies, payroll data and credentials are never logged.
Do not enable Bedrock model invocation logging or SDK debug logging for this application.
For HTTP 429 `ThrottlingException`, check the account's applied on-demand request and token quotas for the model in the target Region in AWS Service Quotas before retrying. The error alone does not distinguish a zero quota from temporary rate limiting.

## Latest recorded live attempts
Recorded from the owner's observation; nothing here was re-checked from the repository. **The first Mantle result below (2026-12-09) was observed
through the earlier synchronous request path, where a GET called the provider. It is evidence for the provider, transport and validation, not for
the asynchronous worker flow. The asynchronous flow has its own separate entry after it.**

### Sydney (2026-12-05)
- A single live `Converse` request to Amazon Nova Micro (`amazon.nova-micro-v1:0`) in Sydney (`ap-southeast-2`) returned **HTTP 429
  `ThrottlingException`**.
- The account's applied on-demand quotas for that model in that Region were both **zero** (requests per minute and tokens per minute). The
  zero quotas are the blocker for that Sydney model, not a code fault.
- The local API returned the saved breakdown, and its totals matched the payslip.
- **Not verified:** any successful live model output, the real Converse reply behaviour, and the billing impact (unconfirmed).

### London (2026-12-06)
- The application's live request to Amazon Nova Micro (`amazon.nova-micro-v1:0`) in Europe (London) (`eu-west-2`) returned **HTTP 403 `AccessDeniedException`**, and the app fell back to the saved breakdown.
- A separate CLI request hit the **daily token limit**, and the applied Nova Micro quota in London was **0 tokens/day**.
- **Cause of the app's 403: unknown.** AWS Support has been contacted and the case is pending.
- **Not verified:** any successful live model output, and the billing impact (unconfirmed).

### London, Mantle (2026-12-09)
- Owner-observed end-to-end smoke test of the local app with `api=mantle`, `model-id=openai.gpt-oss-20b` and `region=eu-west-2`.
- One explanation request for Synthetic Employee A's January 2026 paid payslip returned the AI-assisted explanation label and **3 statements**.
- The model selected which saved figures to show; the app supplied the wording, amounts and links.
- This is a single manual observation, not an automated test. The Nova Micro failures above are unchanged and still apply to that model/API.
- **Not verified:** the billing impact (unconfirmed).

### London, Mantle, asynchronous flow (2026-12-09)
- Owner-observed live API smoke test of the asynchronous flow against the `hrpayroll_demo` database, with `api=mantle`,
  `model-id=openai.gpt-oss-20b` and `region=eu-west-2`. This is separate from the synchronous Mantle result above.
- For Synthetic Employee A's January 2026 paid payslip: the initial `GET` returned `NOT_REQUESTED`, one `POST` returned **HTTP 202**, and polling
  reached `SUCCEEDED` with the AI-assisted label and **3 statements**.
- The first `GET` returned **HTTP 500** because the `payslip_explanation` table was missing: the demo database had not yet had migration V19
  applied. Applying V19 and restarting the app resolved it (see the setup step below).
- This is a single manual observation of API calls, not an automated test.
- **Not verified:** the billing impact (unconfirmed), and the browser flow (button, polling, leave-and-return) of the asynchronous path.

Account identifiers, request IDs, support case IDs and credentials are deliberately not recorded in this repository.

## Before enabling (owner)
Verify the region and model access and the data-retention terms of the chosen model/API, estimate spend against the credit ceiling, and enable the
model in the AWS account. Then set `hrpayroll.explanation.bedrock.enabled=true`, `region` and `model-id`, and
`hrpayroll.explanation.worker.enabled=true`.

## First live check of the asynchronous flow (owner)
The API path was observed on 2026-12-09 (see above). The browser steps below, and the billing check, have **not** been done.

0. **Setup:** apply any pending Flyway migrations (V19 creates `payslip_explanation`) to the demo database **before starting the async worker**.
   Without it, the first `GET` fails with HTTP 500 because the table is missing. Restart the app after applying.
1. Start the app with both switches on. As Synthetic Employee A open a Paid payslip's **Explain my pay**: the saved breakdown shows at once with the
   sample label and a **Get an AI-assisted explanation** button.
2. Click it once. Expect one `POST` (202) and then `GET` polls roughly every 2 s. Reloading or clicking again must not queue a second job.
3. Expect the result within the provider timeout plus about 3 s: statements and the accepted label, or the saved breakdown with the fallback label.
4. Leave and return: the same result appears with no `POST` and no new provider call. Check `select status, attempt_marked_at, last_error_code from
   payslip_explanation` (one row, terminal). Check the provider's invocation count in the AWS console: one call for this record.
5. With either switch off and the app restarted, the page shows the sample label and no button, and a POST returns `UNAVAILABLE` with nothing queued.
