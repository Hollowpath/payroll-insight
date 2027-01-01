# Bedrock-backed "Explain my pay" (optional, off by default)

> **Document type: design and operations reference for an optional feature, with dated recorded live attempts** (section "Latest recorded live attempts", kept as observed, including failures). Map: [hosted-and-aws-guide.md](hosted-and-aws-guide.md).
>
> **Status as of 2026-12-21.** The design below is the current one and matches the code. The provider contract changed during development; the earlier wording and the current contract are reconciled in "Provider contract: earlier and current". Live evidence is the owner's observation only, and billing is unconfirmed for every live attempt. In the 2026-12-20 AWS rehearsal one employee explanation was requested and displayed in the browser (Bedrock configured for London; the provider invocation, backend job record and attempt budget were not checked).

## Insights (richer, deterministic, with or without a model)

The explanation page also carries `insights`: points the **server** writes from the saved payroll result, whether or not any model is called.
Types: `DAYS_SUMMARY`, `BASIC_PAY_DERIVATION`, `OVERTIME_SUMMARY`, `CONTRIBUTION_BASIS`, `PCB_CONTEXT`, `MONTH_COMPARISON` (needs an earlier Paid month of
the same employee) and `DEDUCTION_GLOSSARY`. Each is produced only when it says something the totals do not (an ordinary full month has no proration
or overtime point), and only after the server re-checks the arithmetic it is about to state (paid = scheduled − unpaid; basic = monthly × eligible ÷
calendar days rounded half-up; overtime = the once-rounded-up sum; PCB equals the saved deduction). A statement that does not reconcile is left out
and logged. The wording states saved figures and relations the calculator defines; it never states a cause of a change (the comparison ends "These
figures do not record why they changed.").

A cited figure links to the payslip it comes from: this month's figures to this payslip, the previous month's net pay in a comparison to that month's own payslip. What a model may select for a type is only what that type's statement actually cites for this payslip (not the type's whole catalogue), so an id the payslip does not have (EIS when exempt, SKBBK when zero, overtime when none) is rejected.

Every cited value has a `unit`: `MYR` (money), `DAYS`, `MINUTES` or `COUNT`; a day count or minutes is never rendered as money.

**What the provider receives:** only the month, the insight types that apply and fixed evidence ids. **No amount, day count or other figure is sent**
(`Evidence.amount` is null). The AI action only asks the model to choose which of the existing points to show first; it writes nothing new. The model only orders the points; the server renders every word and number. Results stored before this change (the three
composition types) validate and render exactly as before, with the insights beside them; the access rule is unchanged (an employee reads only their
own Paid payslip).


Status: the PostgreSQL-backed asynchronous flow (POST queues, a worker calls the provider, GET and polling read the saved result) is implemented
and tested offline with a fake provider. The owner observed one live API smoke test of it on 2026-12-09 (see
[London, Mantle, asynchronous flow](#london-mantle-asynchronous-flow-2026-12-09)); **browser submission and polling of the async flow was not separately verified** (viewing a saved result in the browser was observed on 2026-12-10, and on 2026-12-20 an employee's explanation of February pay was requested and displayed in the browser of a temporary AWS rehearsal, with its backend diagnostics and attempt budget not checked; see [the entry](#aws-rehearsal-browser-explanation-2026-12-20)). The provider seam itself was implemented earlier and tested offline with a fake Bedrock client. Live Nova Micro Runtime attempts failed in Sydney (2026-12-05, HTTP 429
`ThrottlingException`) and London (2026-12-06, HTTP 403 `AccessDeniedException`). The owner then observed one successful end-to-end smoke test
on 2026-12-09 using the opt-in Mantle API with `openai.gpt-oss-20b` in `eu-west-2` (see
[Latest recorded live attempts](#latest-recorded-live-attempts)). The cause of the London Nova Micro 403 is unknown and an AWS Support case is
pending. **Nova Micro Runtime live output remains unverified, and billing is unconfirmed for every live attempt.** Bedrock is **off by default**. Live calls, model
activation and spending are the owner's decisions.

## What the employee sees

The page opens with **What changed**: sentences the server computes from this payslip and the previous Paid one, without any model, naming the saved amounts that make up the change in net pay (for example overtime and its work date). They say what differs, never why a salary or record changed. The points and the full earnings and deductions are collapsed under **Details behind your pay** and **All earnings and deductions**. A model, when enabled, only reorders the points inside those details.

![Explain my pay after a rejected Amazon Bedrock reply: the computed answer, then the fallback note.](screenshots/current/explain-my-pay-fallback-desktop.png)

*A fallback: the reply was rejected and the saved breakdown is shown.*

## What it does
"Explain my pay" has a provider seam. With no provider (the default) the answer is the saved breakdown, labelled
"Sample explanation — no AI model called." With the Bedrock provider enabled, the model is asked only to **put the applicable points in order of importance**: the server decides which statement types apply to this payslip (the insights above), and the model returns the types the reader most needs, most important first, each with the fixed evidence ids that support it. The server validates every id and type again, requires each statement's headline figure
(`total.gross`, `total.deductions` or `total.net`), renders the sentences and amounts from the caller's saved payslip, and resolves the links.
The model never supplies text, amounts or links. The caller's own paid payslip is authorized before anything is queued or read.

### Provider contract: earlier and current
- **Earlier wording (kept for the record).** The first design and this page's earlier text said the model "chooses which approved statement types apply and which evidence ids support each", and the accepted label said the model "chose which saved figures to show". That described the three original composition types, where selection decided what appeared.
- **Current contract (matches `BedrockExplanationProvider` and the label constants).** The statement types that apply are computed by the server from the saved result; the model's system prompt asks it to "decide the order of the points", not to write an explanation, and it receives no amounts. It must reply with exactly `{"choices":[{"type":...,"evidenceIds":[...]}]}`, using only types and evidence ids from its input and including each choice's headline evidence id. Anything else falls back to the saved breakdown. The accepted label is "AI-assisted explanation — an Amazon Bedrock model chose which points to show first. The wording, amounts and links come from your saved payslip, not from the model."
- **What did not change.** The reply shape, the server-side re-validation, the access rule (an employee reads only their own Paid payslip) and the fallback behaviour. Results stored before the insights were added still validate and render as before.
- **Consequence for the 2026-12-20 browser observation.** The owner found the displayed explanation insufficiently informative. With this contract the model can only reorder server-written points, so the informativeness of the page comes from the insights, not from the model; see `docs/deployment-verification-2026-12-20.md`.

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
nobody can process reports `UNAVAILABLE`. PostgreSQL polling is the default delivery mode.

## Optional SQS delivery (off by default; implemented and tested offline; live API smoke test passed 2026-12-10)
`hrpayroll.explanation.delivery-mode` is `postgres` (default: the scheduled poller above claims due rows) or `sqs`. PostgreSQL stays authoritative
in both: the row is the job, its lease and its result; SQS only carries a wake-up message naming the row. `POST` never calls SQS.

| Part | Behaviour |
|---|---|
| Message | `{"v":1,"explanationId":"<uuid>"}` and nothing else (no employee, run, amount or text). Anything else is invalid. |
| Relay (own thread) | Publishes outside any DB transaction: reserve due rows (`next_publish_at` +60 s, `FOR UPDATE SKIP LOCKED`), send, record the outcome. A failed send backs off 5 s doubling to 5 min and is retried forever; a success schedules the next possible send after `republish-after` (default 5 min), which recovers a lost or dead-lettered message. A row is due only while `QUEUED`, due and **not under an unexpired lease** (an expired lease is recovered). Duplicate sends are harmless. |
| Consumer (own thread) | Claims **by id** with the poller's exact rules (`QUEUED`, due, no unexpired lease), then the same marker, provider call and fallback; records `processed_via=SQS`. A message is deleted only when the row is missing or already terminal, or this consumer reached a terminal result (`SUCCEEDED`, `FALLBACK`, `RECOVERED_FALLBACK`). A leased or not-yet-due row, a lost lease, a database error or an invalid message is left, and the queue redelivers it (dead-letter after `maxReceiveCount`). With no provider bean nothing is received. A crash after the marker is finished as `ATTEMPT_UNFINISHED` on redelivery with **no second provider call**. |
| No masking | In `sqs` mode the PostgreSQL poller bean is **not created**, so a record is processed only because a message named it. `processed_via` (`POLL` or `SQS`) records which path finished each row. A broken queue shows as rows that stay `QUEUED`. |

Both threads are separate from the shared Spring scheduler (a long poll cannot delay the PDF worker). The worker and Bedrock stay opt-in: `sqs` mode
needs `worker.enabled=true` and a provider, or nothing is accepted. Settings: `hrpayroll.explanation.delivery-mode`, and under
`hrpayroll.explanation.sqs.`: `queue-url` and `region` (no defaults; missing either stops startup), `relay-enabled` and `consumer-enabled` (both
default `true`), `relay-interval-ms` (3000), `batch-size` (5, 1 to 10), `republish-after` (5m, at least 1m), `wait-seconds` (20, 0 to 20). Startup calls
`GetQueueAttributes` once and fails if the queue is unreachable; it warns if the queue's visibility timeout is shorter than the 2-minute lease.
Migration V20 adds `next_publish_at`, `publish_attempts`, `enqueued_at`, `sqs_message_id` and `processed_via` with column-level `UPDATE` grants only
(no table-level `UPDATE`, no `DELETE`); apply it before starting (as with V19).

### Queue setup (owner)
1. Create a **standard** queue and a dead-letter queue in the Bedrock region (`eu-west-2`). Main queue: visibility timeout **150 s** (longer than the 120 s
   lease), receive wait 20 s, retention 1 day, SSE-SQS encryption. DLQ: retention 4 days. Redrive policy on the main queue: `maxReceiveCount` **10**
   (above the 5 pre-marker attempts, so the application's own fallback fires first).
2. Allow the application's role, on the **main queue's ARN only**: `sqs:SendMessage`, `sqs:ReceiveMessage`, `sqs:DeleteMessage`,
   `sqs:GetQueueAttributes`. Nothing on the DLQ; the owner inspects it in the console. Credentials come from the SDK's default chain.
3. Set `hrpayroll.explanation.delivery-mode=sqs`, `hrpayroll.explanation.sqs.queue-url` and `.region`, plus the worker and Bedrock settings above.
   Cost and every live call are the owner's decisions.

### SQS smoke test (owner; passed at API level on 2026-12-10, see [the result](#london-sqs-and-mantle-2026-12-10)): one test, two phases
Use a Paid payslip with **no explanation row yet** (Synthetic Employee A's January 2026 already has one), a database with V20 applied, and
`relay-enabled=true`, `consumer-enabled=false`.
1. `POST` the explanation: expect 202. In SQL: one row, `status=QUEUED`, `enqueued_at` and `sqs_message_id` set within a few seconds, `processed_via` null.
2. Wait 30 s: the row is still `QUEUED` with `attempts=0`, and the console shows 1 visible message. Nothing but SQS can process it (no poller exists).
3. Restart with `consumer-enabled=true`. Polling reaches `SUCCEEDED` (or `FALLBACK`) within the provider timeout plus a few seconds.
4. Check the row: `processed_via='SQS'`, `attempt_marked_at` set. Check: the main queue and the DLQ are empty and the provider's invocation count is **1**.
Passing proves SQS delivered the job. Billing and the browser flow are separate and still unverified. The 2026-12-10 run passed (see the result below).

## Labels (the `sample` field of the response)
| Case | Label |
|---|---|
| No provider, or the provider could not even be obtained | Sample explanation — no AI model called. |
| Accepted Bedrock output | AI-assisted explanation — an Amazon Bedrock model chose which points to show first. The wording, amounts and links come from your saved payslip, not from the model. |
| Saved breakdown after a Bedrock attempt (timeout, service error, malformed, oversized or rejected output) | Saved breakdown — an Amazon Bedrock explanation was attempted but not used. |
| Saved breakdown because the daily provider cap was already used up (no model was asked) | Saved breakdown — the daily limit for provider-assisted explanations was reached, so no provider was asked. |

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

## Daily attempt cap (shared, default 10 per UTC day)
`hrpayroll.explanation.bedrock.daily-attempt-cap` (default `10`; environment `HRPAYROLL_EXPLANATION_BEDROCK_DAILY_ATTEMPT_CAP`) limits provider
attempts per **UTC day**, counted by the **operational** clock (real time, never the demo-offset business clock). The count lives in PostgreSQL
(table `explanation_provider_budget`, one row per day, added by migration V21), so every worker, every replica and both delivery paths (the poller
and the SQS consumer run the same worker code) draw from the same cap. A value below 1 means no provider attempt is made at all.

- **Reservation.** One unit is taken in the same transaction that sets `attempt_marked_at`, with a single atomic upsert that only succeeds while the
  count is below the cap; concurrent workers cannot pass it. If that transaction rolls back, the unit and the marker are both undone.
- **When the cap is used up.** The record is finished at once as the saved breakdown (`status` `FALLBACK`, `last_error_code` `DAILY_LIMIT`, the label
  above, no `attempt_marked_at`). No provider is called and **no automatic retry is scheduled**: the record is terminal. A person who still wants an
  AI-assisted answer after the day rolls over needs a new request path; there is deliberately no re-queue.
- **What does not count.** Records that already carry a marker (recovered after a crashed worker), records that fail before the marker, and every
  already-saved result. Existing results stay readable unchanged; the cap only affects new attempts. A retried SQS message for a finished record
  does nothing.
- **Checking it.** `select usage_day, attempts from explanation_provider_budget order by usage_day desc limit 7;` and
  `select count(*) from payslip_explanation where last_error_code = 'DAILY_LIMIT';`. A day that reached the cap shows `attempts` equal to the setting.
  The cap bounds attempts, not spend: the model price, token limits and the AWS-side budget stay the owner's decisions.
- **Raising it.** Change the setting and restart; already-saved `DAILY_LIMIT` fallbacks are not revisited.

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

### London, SQS and Mantle (2026-12-10)
- Owner-observed live API smoke test of SQS delivery against the `hrpayroll_demo` database after migration V20, using London SQS and Bedrock
  Mantle, for the February 2026 synthetic paid payslip.
- One `POST` returned **HTTP 202**. After 30 seconds with the consumer off, the job was `QUEUED` with 1 visible message and 0 in flight.
- After restarting with the consumer on and the relay off, `GET` returned `SUCCEEDED` with **3 AI-assisted statements**.
- SQL showed `processed_via=SQS`, `attempts=1` and the provider attempt marker set. Both queues showed 0 visible and 0 in flight.
- **SQS status: passed** for this API-level smoke test. This is a single manual observation, not an automated test.
- **Not verified:** the billing impact (unconfirmed), and browser submission and polling (see the next entry for the saved-result view).

### Local browser, saved SQS/Mantle result (2026-12-10)
- Owner-observed in the local browser: February's saved SQS/Mantle result was opened, the owner returned to the payslip, and reopened the same
  **3 AI-assisted statements**.
- The PDF was pending, and the worker and Bedrock were disabled for this check.
- This is a single manual observation of viewing a saved result, not an automated test.
- **Not verified:** browser submission and polling (the button, `POST` and `GET` polling), and the billing impact (unconfirmed).

### AWS rehearsal, browser explanation (2026-12-20)
- Owner-observed in the browser of a temporary AWS rehearsal (infrastructure in Singapore, Bedrock Mantle `openai.gpt-oss-20b` configured for London): an employee requested an AI-assisted explanation of February pay and the displayed result showed gross RM 3,900.00, deductions RM 469.90 and net RM 3,430.10, matching the payslip. The owner judged the explanation **insufficiently informative**.
- **Observed:** the request and the displayed result in the browser. **Not checked:** the backend job record and diagnostics (status, delivery path, fallback label, error code) and the usage-budget record, so that the provider call ran and was counted against the daily cap is not verified here. Billing is pending.
- This is a single manual observation, not an automated test. Record: [deployment-verification-2026-12-20.md](deployment-verification-2026-12-20.md).

Account identifiers, request IDs, support case IDs and credentials are deliberately not recorded in this repository.

### AWS rehearsal, 1 January 2027 (revision `ffbe9fa`)
- Observed in the browser: a saved explanation labelled as AI-assisted, on the screen design before the change above. Job record, budget and billing were not checked. Record: [deployment-verification-2027-01-01.md](deployment-verification-2027-01-01.md).

### Local run, 1 January 2027 (after the change)
- One job, `FALLBACK` with `REJECTED_EVIDENCE`: the reply cited an evidence ID that the point did not allow, so nothing from the model was used. The provider contract was not changed by this work. It was not retried: a job gets one provider call.
- **Open:** having a model write the explanation. It would need pay figures sent to the provider, checks on generated text and a new disclosure.

## Before enabling (owner)
Verify the region and model access and the data-retention terms of the chosen model/API, estimate spend against the credit ceiling, and enable the
model in the AWS account. Then set `hrpayroll.explanation.bedrock.enabled=true`, `region` and `model-id`, and
`hrpayroll.explanation.worker.enabled=true`.

## First live check of the asynchronous flow (owner)
The API path was observed on 2026-12-09 (see above). Viewing a saved result in the browser was observed on 2026-12-10 (with the worker and Bedrock disabled). A browser request and displayed result were observed on 2026-12-20 in an AWS rehearsal (see above), without checking the backend diagnostics. The step-by-step browser submission and polling check below, with the database queries, and the billing check, have **not** been done.

0. **Setup:** apply any pending Flyway migrations (V19 creates `payslip_explanation`) to the demo database **before starting the async worker**.
   Without it, the first `GET` fails with HTTP 500 because the table is missing. Restart the app after applying.
1. Start the app with both switches on. As Synthetic Employee A open a Paid payslip's **Explain my pay**: the saved breakdown shows at once with the
   sample label and a **Get an AI-assisted explanation** button.
2. Click it once. Expect one `POST` (202) and then `GET` polls roughly every 2 s. Reloading or clicking again must not queue a second job.
3. Expect the result within the provider timeout plus about 3 s: statements and the accepted label, or the saved breakdown with the fallback label.
4. Leave and return: the same result appears with no `POST` and no new provider call. Check `select status, attempt_marked_at, last_error_code from
   payslip_explanation` (one row, terminal). Check the provider's invocation count in the AWS console: one call for this record.
5. With either switch off and the app restarted, the page shows the sample label and no button, and a POST returns `UNAVAILABLE` with nothing queued.
