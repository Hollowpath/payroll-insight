# Payroll Insight: visual redesign direction (historical: approved and implemented)

> **Historical record.** This direction was approved and implemented locally, then polished (scrollable table regions, holiday locks, session banner placement, explanation cards). It was written before implementation, so details differ from the finished interface; the current interface is shown in the [README screenshots](../README.md#screenshots). Not deployed to AWS. Codex's findings were merged during implementation.

Original text follows.

Evidence: `payroll-insight-visual-qa-2026-12-20/REPORT.md` (13 findings, 162 page captures). Further review findings (below) were merged into section 6 during implementation.

## 1. Direction

Keep what the report says works (complete dark theme, visible focus, semantic headings, plain-language copy, amber compliance notices, role-specific navigation).
Change the character from "government form" to "finished payroll product": calm, precise, numerate.

- **Identity.** A small wordmark "Payroll Insight" with a simple mark, used identically in the app header, the sign-in page, the access-denied page and (via Cognito managed-login branding, later) the hosted sign-in. One accent colour (the existing blue) plus semantic green, amber and red; no per-role colours. The role is shown as a quiet label in the account menu, not as a different look.
- **Type.** One family everywhere (a system UI stack that also sets the Cognito font later), a five-step scale (page title, section title, body, label, caption), minimum 13px for table headers and captions, tabular numerals and right-aligned money.
- **Surfaces and lines.** Heavy 2px black borders stop being the default. Inputs keep a clear 1px/1.5px control border (contrast kept at 3:1) with a strong focus ring; secondary buttons become tonal; the heavy rule remains only as the page-title separator; cards use a soft border and a subtle surface step instead of frames.
- **Spacing.** One 4px-based scale, one field-width token, one section-heading pattern, 44px touch targets on touch devices, 24px minimum everywhere.

## 2. Components

| Component | Change |
|---|---|
| Buttons | primary (solid), secondary (tonal), quiet (text), destructive (red). Disabled keeps the solid shape with reduced contrast, `aria-disabled`, and a reason shown beside it where the cause is not obvious. |
| Status pills | One pill component, never wraps (`white-space: nowrap`), icon-or-dot plus text so colour is not the only cue. |
| Filters | Segmented control with `aria-pressed` and a filled selected state (Approvals, Payroll, Leave). |
| Tables | One responsive table: a real table from 640px, stacked label/value cards below it, the card layout already used by Employees. Row-wide link area, min height 44px on touch. |
| Forms | Two columns above ~900px, grouped under one section-heading pattern; help text beside the field; "confirm" checkboxes only where a change is destructive. |
| Notices | Span the content column; amber for compliance, red for errors, neutral for information. |
| Empty and access states | Heading, one sentence, one next action; the not-available page names the role and links to the person's home. |

## 3. Navigation and shell

- Desktop and tablet (from 768px): the existing single bar, brand left, navigation centre, notifications, theme and account right.
- Mobile: one row (brand left; bell, theme, menu icon right). The account moves into the menu sheet. Notifications and the menu are overlay sheets that close on Escape, outside click and route change, never both open, and never push content.
- No 15px seam: verify in a normal window and fix with `scrollbar-gutter` if real.

## 4. Pages

- **Holidays:** list first (year, type filter, the holiday table), then one "Add holiday" action that opens a dialog with the type chosen inside (add, record binding Federal, adopt optional State). Calendar status shown as a summary line; reopen asks for its reason only after the button is pressed. Edit and delete get text labels and a confirm step.
- **Substitute days:** the card layout below 640px, status pill that cannot wrap, date input and button on their own row.
- **Payroll and comparison pages:** same page header, same table component, same money formatting; notices full width; the run state shown as a stepper-style summary.
- **Explain my pay:** top summary (net pay, change from last month, one line each), then insights as scannable cards with the figures in a right-aligned list; the evidence link opens the payslip, or for a comparison the comparison page for both months, not just the single payslip.
- **Sign-in:** vertically centred card with brand mark; the Cognito page is configured separately.

## 5. Out of scope and unchanged

Payroll rules, access controls, compliance copy, session behaviour and the five recently fixed behaviours are not touched; the redesign is CSS, markup and component structure. Existing tests are the safety net and are extended for new structure (menu, sheets, dialogs, cards).

## 6. Verification plan

- Local application, three roles, desktop 1440, tablet 820, mobile 390, light and dark: labelled before and after screenshots (same routes as the QA report).
- Automated audit repeated per page: horizontal overflow, text under 12px, target size, contrast, unlabelled controls.
- Frontend lint, typecheck and the full suite; the backend is untouched except where an evidence link needs a comparison route.

## 7. Questions asked, and the answers

1. **Additional review findings:** supplied and merged. The cream-and-serif payroll pages clashed with the rest of the application; net pay, available leave and payroll status needed stronger hierarchy; the "HR & Payroll" header was inconsistent with the Payroll Insight brand; and status labels wrapped on mobile in leave requests as well as substitute days.
2. **Brand:** keep the blue accent, the Payroll Insight wordmark and a simple geometric mark.
3. **Delete on Holidays:** a confirmation dialog.
