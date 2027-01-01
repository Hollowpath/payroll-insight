# Payroll Calculator

A what-if calculator for one month of 2026. It shows how a change in salary, dates, leave, overtime or tax details would affect take-home pay and employer cost. It saves nothing and is not an official payslip.

## Who sees what

Every signed-in role can open **Calculator**.

| Signed in as | Starting values |
|---|---|
| Employee or Payroll Officer with a salary on record | Their own records for the chosen month, marked **personal** |
| Admin, or a user with no salary on record | A made-up example person, marked **synthetic**; only the company holidays come from the company calendar |

The API has no employee parameter: personal values are only ever read for the employee record of the signed-in account. Each prefilled field says where it came from (personal, company, synthetic or unavailable). When year-to-date pay, EPF and tax cannot be taken from earlier Paid months, `0.00` is shown as a stated assumption.

Figures update as you change the inputs; there is no button to press. **Reset to baseline** undoes your edits.

![The calculator showing a personal baseline for February 2026.](screenshots/current/calculator-desktop.png)

## How it calculates

`POST /api/calculator/compare` validates a baseline and a scenario, then runs both through `EmployeeMonthCalculator`, the same class the payroll run uses. There is no second set of statutory formulas, and the browser does no money arithmetic: amounts and differences arrive as decimal strings.

- The response lists differences (scenario minus baseline) in a fixed order.
- Overtime is checked and valued with the salary and occupational classification in effect on each work date, as approval does. The scenario shows every dated entry, and they can be edited.
- A scenario outside the supported payroll profile returns `200` with the reasons and no amounts, as a run would block that employee.
- Invalid input returns `400` with a message against each field.
- Inputs are bounded (for example 24 salary lines, 40 leave entries, 31 overtime lines, two decimal places for money).

## What it does not do

- It only covers what the payroll engine supports ([payroll scope](payroll-scope.md)): calendar year 2026 and the supported employee profile.
- It does not check leave balances, leave or overtime approval, calendar completion or payment timing.
- A personal baseline is built from today's records. It is not a copy of any saved payslip.

## Tests

`CalculatorCompareTest` checks parity with the engine and field validation; `CalculatorApiIT` checks defaults, roles and that nothing is written; `Calculator.test.tsx` covers the screen.
