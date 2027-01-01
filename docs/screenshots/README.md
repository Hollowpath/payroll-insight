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

The Review images were captured at `efcba8a`. The others were captured at `f8539ca` or from its stored result; those screens did not change in `efcba8a`.

## Still without a current capture

These screens have only earlier captures, or none:

- Payroll run page (`officer-payroll-run-*`, earlier)
- Company payroll comparison (`admin-company-comparison-*`, earlier, dark theme)
- Company holidays (`admin-holidays-*`, earlier)
- Dark theme of any redesigned screen, including the phone payslips page (`employee-payslips-mobile-dark-*` is earlier)
- Review work-date answer (`officer-payroll-review-work-date-desktop-light.png`, earlier)
- Readiness with the new "Next" guidance, the leave and holiday year warnings, overtime times, and the notification panel
- Calculator with an edited scenario

## Earlier captures

The files directly in this folder and in `full/` date from before these changes. [Release notes v0.2.0](../release-notes/v0.2.0.md) use some of them, so they are kept unchanged.
