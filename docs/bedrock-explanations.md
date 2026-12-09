# Bedrock-backed "Explain my pay" (optional, off by default)

Status: implemented and tested offline with a fake Bedrock client. Live Nova Micro Runtime attempts failed in Sydney (2026-12-05, HTTP 429
`ThrottlingException`) and London (2026-12-06, HTTP 403 `AccessDeniedException`). The owner then observed one successful end-to-end smoke test
on 2026-12-09 using the opt-in Mantle API with `openai.gpt-oss-20b` in `eu-west-2` (see
[Latest recorded live attempts](#latest-recorded-live-attempts)). The cause of the London Nova Micro 403 is unknown and an AWS Support case is
pending. **Nova Micro Runtime live output remains unverified, and billing is unconfirmed.** Bedrock is **off by default**. Live calls, model
activation and spending are the owner's decisions.

## What it does
"Explain my pay" has a provider seam. With no provider (the default) the answer is the saved breakdown, labelled
"Sample explanation — no AI model called." With the Bedrock provider enabled, the model is asked only to **choose** which approved statement types
apply and which evidence ids support each. The server validates every id and type again, requires each statement's headline figure
(`total.gross`, `total.deductions` or `total.net`), renders the sentences and amounts from the caller's saved payslip, and resolves the links.
The model never supplies text, amounts or links. The caller's own paid payslip is authorized before the provider is ever reached.

## Labels (the `sample` field of the response)
| Case | Label |
|---|---|
| No provider, or the provider could not even be obtained | Sample explanation — no AI model called. |
| Accepted Bedrock output | AI-assisted explanation — an Amazon Bedrock model chose which saved figures to show. The wording, amounts and links come from your saved payslip, not from the model. |
| Saved breakdown after a Bedrock attempt (timeout, service error, malformed, oversized or rejected output) | Saved breakdown — an Amazon Bedrock explanation was attempted but not used. |

## Settings (`hrpayroll.explanation.bedrock.*`)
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
Recorded from the owner's observation; nothing here was re-checked from the repository.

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

Account identifiers, request IDs, support case IDs and credentials are deliberately not recorded in this repository.

## Before enabling (owner)
Verify the region and model access and the data-retention terms of the chosen model/API, estimate spend against the credit ceiling, and enable the
model in the AWS account. Then set `hrpayroll.explanation.bedrock.enabled=true`, `region` and `model-id`.
