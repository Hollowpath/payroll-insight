# Bedrock-backed "Explain my pay" (optional, off by default)

Status: implemented and tested with a fake Bedrock client only. **No live AWS call has been made, no model has been activated and nothing has been
spent.** Those are the owner's decisions.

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

CLI profiles authenticated with `aws login` are supported: the `signin` module is on the runtime classpath, so the default chain can use
those login credentials (set `AWS_PROFILE`, or use the default profile). Nothing in the application stores or logs credentials.

## Bounds and failure handling
A hard in-process deadline applies even if the client hangs (the SDK call timeout is set too); the reply is capped in bytes and must be exactly
`{"choices":[{"type":...,"evidenceIds":[...]}]}`; concurrent calls are limited, and a busy provider falls back immediately. Every failure gives the saved
breakdown with no partial provider output. Request and response bodies are never logged: logs carry the exception class and a fixed message only.
Do not enable Bedrock model invocation logging or SDK debug logging for this application.
For HTTP 429 `ThrottlingException`, check the account's applied on-demand request and token quotas for the model in the target Region in AWS Service Quotas before retrying. The error alone does not distinguish a zero quota from temporary rate limiting.

## Before enabling (owner)
Verify the region and model access and the data-retention terms of the chosen model/API, estimate spend against the credit ceiling, and enable the
model in the AWS account. Then set `hrpayroll.explanation.bedrock.enabled=true`, `region` and `model-id`.
