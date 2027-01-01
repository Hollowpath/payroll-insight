# AI Payroll Review

A read-only investigation of a payroll run for the Admin and the Payroll Officer: what changed, by how much, for whom, which saved records show it, and what the records cannot prove. Open it from a run page (**AI Payroll Review**). Questions can be asked in English or Malay, with follow-ups.

**With the default configuration no AI model is used.** Built-in rules read the question and choose the checks. Every answer says which way it was produced.

![Replay of a Review answer in English: the answer, the model disclosure, then follow-up questions.](screenshots/current/payroll-review-en-replay-desktop.png)

*A replay, not a new model response: suggestions from an earlier Amazon Bedrock call shown over a local answer with no model.*

## Reading an answer

1. **The first sentence** says what changed and why, for example "Company net pay rose by RM 52.51, mainly because overtime pay added RM 54.81." The reason comes from the saved amounts, so it is the same with or without a model. The other parts that moved follow it.
2. **A line of ordinary text** says whether a model was used, and what it did.
3. **Follow-up questions** sit directly under the answer, with **Type another question** to go back to the input.
4. The compared pair and anything the records cannot show come next.
5. **Show evidence and calculations** opens the contributors, findings and reconciliation.

## What it compares

| Comparison | Base side |
|---|---|
| Previous Paid month (default) | The approved revision of the latest earlier month that is Paid. If that is not the month just before, the answer says so |
| Earlier revision | A lower revision number of the same run, named or chosen |
| Named month | The displayed revision of that 2026 month, with a note when it is not Paid |

The selected side is the revision the run page displays, unless another is chosen. A comparison that does not exist is reported as unavailable; no other revision or month is substituted.

**Which pair a turn uses**, in order: what the question names; a choice sent with the request; the pair of the previous turn (both revision numbers); the default. The screen's two dropdowns show the pair of the last answer. Each turn looks both revisions and any employee up again.

**Targets that cannot be honoured as named** are asked about, with exact choices, or reported as unavailable: the revision or month under review as its own target, the same one twice, more than two revisions or more than one other month, a revision together with a month, a revision named other than by number ("the first revision"), bare numbers ("2 versus 1"), and another year.

Figures come from the saved revisions: the immutable canonical payload and the saved result rows. Today's profile, salary, leave and overtime records are not used as evidence. The one current-data read is which employee record holds the Payroll Officer role, and the answer says so.

The review page's own labels follow **Answer language** (English or Bahasa Melayu); the application header and navigation stay in English. The transcript shows the choice or follow-up you clicked, by its label. Both are newer than v0.2.0.

## Answers

- Differences are exact decimal arithmetic on saved amounts, with a reconciliation of basic pay, overtime, each deduction and net pay, and any unexplained residual.
- Each finding is marked **saved record**, **calculated from records** or **not available**.
- A blocked or absent side has no amounts, so no change is calculated against zero.
- A question that could mean several people or comparisons gets a clarification with explicit choices.
- Follow-ups carry a small context (comparison, revision numbers, one employee ID, intent, check names) held by the browser. The server treats it as untrusted and resolves and authorizes it again.

## The model's part

```
question → local reading (closed list of topic codes) → server picks and authorizes records
         → optional model orders fixed checks → server computes and writes the answer
```

The model can only:

- pick the intent when the built-in rules are unsure,
- choose the checks and their order, which can add optional evidence (statutory wage bases and table rows, leave days, "nothing changed" notes) or leave optional sections out,
- say the question is unclear, which makes an uncertain question ask for clarification,
- pick up to three suggested next questions. They are shown first, followed by the built-in suggestions, with repeats and the question just asked removed.

It cannot choose records, hide a money difference, calculate or write any text. Where the question's own words decide the intent, they win over the model. **The added value is likely to be small and has not been measured** (see the recorded check below): tests use offline stubs, which show routing and rejection behaviour, not how well a real model understands anything.

## What a provider receives

The payload is built from a positive allowlist: the language code, up to 24 topic codes, the previous intent and check codes, one yes/no flag for "an employee is in context", and the lists of allowed codes, with a constant instruction. It contains no question text, names, numbers, identifiers, dates, amounts, record contents or error text. The reply must be exactly `{"intent", "checks", "next"}` with known codes, at most 2 KiB; anything else is discarded.

## Fallback

The built-in rules answer when no planner is configured, the provider fails or takes longer than the timeout, the reply is rejected, the daily cap is reached, or two calls are already in flight. Provider errors are not shown to users; only the error type is logged.

## Recorded local check, 1 January 2027

A local run on synthetic data with real Bedrock calls (Mantle, `openai.gpt-oss-20b`, London), before the follow-up change above. The records are browser screens and one job row; billing was not checked.

- **Explain my pay: fell back.** The one job ended `FALLBACK` with `REJECTED_EVIDENCE`: the reply cited an evidence ID that the point did not allow, so nothing from the model was used. The page said "an Amazon Bedrock explanation was attempted but not used". It was not retried.
- **AI Payroll Review: the model's plan was accepted** in four calls (English and Malay, each at two widths). It chose the checks and suggested follow-ups. The answer sentences, including why pay changed, are computed and written by the application and are the same without a model.
- **The suggestions varied and added little.** Three of the four offered back the question just asked, one of them with "Show the evidence"; the fourth offered only "Show the evidence". This is why built-in suggestions are now added.
- **Screens captured after the change are replays.** They combine those recorded suggestions with a local run that had no model. No further call was made, so they are not new Bedrock responses.

**Open:** having a model write the explanation. It would need pay figures sent to the provider, checks on generated text and a new disclosure. No decision has been made.

## Configuration

| Property | Default | Meaning |
|---|---|---|
| `hrpayroll.review.planner.enabled` | `false` | Allows the Bedrock planner. It also needs `hrpayroll.explanation.bedrock.enabled=true`, which turns on the model for Explain my pay too |
| `hrpayroll.review.planner.timeout` | `8s` | Longest wait for a reply |
| `hrpayroll.review.planner.daily-call-cap` | `50` | Calls per UTC day, counted in memory per running instance |

In the hosted demo, set `HRPAYROLL_REVIEW_PLANNER_ENABLED=true` with `EXPLANATIONS=bedrock-mantle` at launch ([runbook, section 21](hosted-demo-runbook.md)).

## Work dates

A date in a question (`2026-01-14`, `14/01/2026`, `14 January`, `14hb Januari`) is a work date. It is removed before months and revision numbers are read, so it never chooses what is compared, and the active pair and employee stay as they were.

- The answer comes only from saved revisions that cover the date: those of the active pair that are in its month, otherwise that month's displayed revision.
- It says whether the date was a paid, leave or holiday date and how many minutes of approved overtime it has. No amount is stored for a single day, so no month totals, reconciliation or contributors are shown with it. This answer is always built offline.
- A date that does not exist, is outside 2026 or has no saved revision is reported as unavailable. "That day", "the 14th", "yesterday", a span or two dates ask for one date.
- Dates that share a month, such as "9 and 10 February", "February 9 and 10" or "9 dan 10 Februari", are each read. The review asks which one to check and offers up to four as choices, keeping the comparison and employee (a comparison named in the same question is covered below). This is newer than v0.2.0.
- A question about a week, a weekend or several days that names no single day gets no figures and no summary of the period. This covers, for example, "last week", "this week", "two weeks ago", "last weekend", "over the weekend", "the last few days", "the past 3 days", "week 3", "the week of 10 February", "the first week of January", "minggu lepas", "minggu lalu", "minggu ini", "minggu sudah", "hujung minggu lepas" and "beberapa hari lepas". The review says it can check one day at a time, not a week or several days, and asks for a work date, in English or Malay. The active pair and employee are kept, so a reply with only a date works. This is newer than v0.2.0, which can return month figures for such a question.
- Loose periods get the same request: "recently", "lately", "the other day", "baru-baru ini", "akhir-akhir ini", "kebelakangan ini" and "tempoh hari". "Most recently" and "recently saved", "recently approved" or "recently submitted" are not treated as periods. This is newer than v0.2.0.
- "On the weekend", "at the weekend", "during the weekend" and "hujung minggu" also ask for a date when the question is about something that happened, such as "Did that employee work on the weekend?". Weekend-rate questions are answered as described below. This is newer than v0.2.0.
- A question about the weekend overtime rate gets a fixed answer, with no figures and no comparison: "This application supports overtime only on normal working days, Monday to Friday, so it has no weekend overtime rate." In Malay: "Aplikasi ini hanya menyokong kerja lebih masa pada hari bekerja biasa, Isnin hingga Jumaat, jadi tiada kadar kerja lebih masa hujung minggu." Overtime entry refuses weekend dates, company holidays and the employee's scheduled substitute holiday. This is not yet released; earlier behaviour, including what was merged before this change, showed month figures for such a question.
- In a conversation, a follow-up that is only about such a period, such as "And last week?" or "Dan minggu lepas?", gets the same request. Without earlier context, or with another subject ("What about the weather last week?"), it is unsupported.
- When the conversation has an employee who is in the compared revisions, the request for a date shows that employee beside it, as the date answer does. This is also newer than v0.2.0.
- A date together with a comparison month or revision asks which is wanted, offering the comparison and the date. The comparison passes the same target checks as a question without a date, so the choice is exactly the named pair, and an unavailable revision or month is reported, not replaced.
- With several dates beside a comparison, the comparison and each date (up to four) are offered. A named revision comparison, such as 2 with 1 while revision 3 is open, is kept by the date choices and by a date typed instead. A named month comparison is only offered as its own choice; the date choices and a typed date keep the current pair. These rules for several dates are not yet released.
- A span or other wording that offers no date choices keeps the named comparison for the date typed in reply. A name the review cannot match or tell apart, beside a comparison and a date, is asked about: which employee and which date. This is also not yet released.
- With no comparison to make (a first run), a day answer still keeps the chosen employee, who is checked against the saved revision on every turn.

Limits: date reading is rule-based, and wording outside what it recognises may get month figures. A count beside a date can be read as a day ("February 30 and 45 minutes" is refused as not a real date). One impossible day in a list ("28 and 29 February") refuses the whole list.
If a comparison named beside a date needs clarifying itself (for example "2 versus 1"), its choices do not keep the date, which has to be asked again.
"May" is also an English word, so it is read more strictly than other months. A reply that is only a May date, such as "9 May", "May 9", "9 and 10 May", "9 May and 10 May", "What about 9 May?" or "9 May please", is read (this is not yet released). With other words or punctuation, such as "(9 May)" or "Badrul, 9 May", the date may be missed, and in a conversation the answer may then show month figures. Inside a longer question, write "on 9 May" or "on May 9"; "9th May" and "9 May 2026" are also read.
The weekend and "recently" rules go by wording, so a general question can be asked for a date, and a question about one weekend can be taken as a rate question.
A request for a date may show the retained employee although the question was about everyone, if it does not say so in words the review recognises, and the date reply then answers for that employee.

## Limits

- The records say what was used and what resulted, not why a salary, declaration, leave or overtime entry changed or who decided it.
- Blocked results save reasons but no amounts.
- Employee breakdown pages show only the revision a run displays, so links for another revision cannot show it.
- The payload checksum is not verified again when a revision is read.
- Question reading is rule-based. A name that matches nobody is recognised only in some forms (capitalised mid-sentence, possessive, or an employee number), and unusual phrasing can be refused or misread. The filter for hostile wording is a heuristic; the privacy boundary does not depend on it.
- A real model has not been tried. Before enabling it: check reply validity and intent choice on representative English and Malay questions, measure latency against the timeout, and confirm cost against the cap.

## Tests

`PayrollReviewIT` (access, revisions, blocked and missing records), `PayrollReviewComparisonIT` (which pair a turn compares, over three revisions), `PayrollReviewPlannerIT` (outbound payload with canary values, fallbacks), `PayrollReviewRehearsalIT` (a two-month synthetic rehearsal produced by the real engine), `PayrollReviewPlanningTest` and `PayrollReview.test.tsx`.
