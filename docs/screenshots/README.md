# Screenshots

All images are of the local application with synthetic data. None was taken on AWS; AWS captures from rehearsals are kept privately by the owner.

## Current (`current/`, January 2027)

| File | Screen | What it is |
|---|---|---|
| `explain-my-pay-fallback-desktop.png`, `full/explain-my-pay-fallback-desktop-full.png` | Explain my pay | **Fallback**: a real Amazon Bedrock call whose reply was rejected |
| `payroll-review-en-replay-desktop.png`, `payroll-review-ms-replay-desktop.png` | AI Payroll Review | **Replay**: suggestions from earlier Bedrock calls over a local answer with no model. Not new responses |
| `calculator-desktop.png` | Calculator | Personal baseline, no edit |
| `my-pay-comparison-desktop.png` | Why did my net pay change? | No model |
| `payslips-phone.png` | My payslips, 390 px | No model |
| `payroll-run-desktop.png` | March payroll | Before preparation, with submission and payment windows |
| `notifications-desktop.png` | Employee notifications | Approved leave and overtime |
| `leave-year-desktop.png` | My leave | Year warning and Show 2026 shortcut |
| `admin-company-comparison-desktop-dark.png` | Admin company comparison, dark theme | February against January |
| `admin-holidays-desktop.png` | Admin company holidays | Complete 2026 calendar |

All were retaken on 1 January 2027 from the code at `11ae6b6` (application code as of `efcba8a`), with no AI model running. The company comparison and the full-page payslip were retaken again after amounts in their paragraphs gained thousands separators. The demo business date is in February 2026. **The "Local demo" badge and the demo date banner are hidden at capture time**; the application still shows them, and nothing else on screen was altered.

## Still without a current capture

These screens have only earlier captures, or none:

- A prepared or Paid payroll run (`officer-payroll-run-*`, earlier; the current run capture is an unprepared month)
- Dark theme of the redesigned screens, including the phone payslips page (`employee-payslips-mobile-dark-*` is earlier)
- Review work-date answer (`officer-payroll-review-work-date-desktop-light.png`, earlier)
- Readiness with the new "Next" guidance, the holiday-page year warning and overtime times
- Calculator with an edited scenario

## Earlier captures

The files directly in this folder and in `full/` date from before these changes. [Release notes v0.2.0](../release-notes/v0.2.0.md) use some of them, so they are kept unchanged.
