# Statutory data: sources, checksums and limits

Payroll Insight calculates EPF, SOCSO, EIS and PCB from five versioned tables that ship in the application as CSV files. This page says where each table comes from, how the application proves it has the table it expects, and what that does and does not establish.

> **Not legal, tax, employment-law or statutory-compliance assurance.** The tables were transcribed or parsed from the sources below and cross-checked by the project owner. No authority or qualified practitioner has reviewed them. Unsupported employees and cases block payroll instead of being estimated. See [payroll-scope.md](payroll-scope.md).

## The five tables
Metadata lives in the `statutory_rule_versions` table (migration [`V10__statutory_rule_versions.sql`](../backend/src/main/resources/db/migration/V10__statutory_rule_versions.sql)). The files are in [`backend/src/main/resources/statutory/`](../backend/src/main/resources/statutory/).

| Rule id | Scheme | Applies to wage months | Source (as recorded in the metadata) | Table file and SHA-256 |
|---|---|---|---|---|
| `EPF_THIRD_SCHEDULE_PART_A_2025_10` | EPF | from 2025-10 | Employees Provident Fund Act 1991, Third Schedule, Part A, effective 1 October 2025: [KWSP document](https://www.kwsp.gov.my/documents/d/guest/third_schedule_from_-1-october-2025) (source PDF SHA-256 `c4904e44…5358b1`) | [`epf-part-a-2025-10.csv`](../backend/src/main/resources/statutory/epf-part-a-2025-10.csv), `a990021b…07ce94` |
| `ACT4_PRE_SKBBK_2024_10` | SOCSO | 2024-10 to 2026-05 | PERKESO Employer Circular No. 3 Year 2024, Appendix 1 (Third Schedule of the Employees' Social Security Act 1969, 65 rows): [circular](https://www.perkeso.gov.my/images/arahan/011024%20-%20EMPLOYERS%20CIRCULAR%20NO.%203%20YEAR%202024%20-%20INCREMENT%20OF%20THE%20WAGE%20CEILING%20FOR%20MONTHLY%20CONTRIBUTIONS%20FROM%20RM5K%20TO%20RM6K.pdf) | [`act4-pre-skbbk-2024-10.csv`](../backend/src/main/resources/statutory/act4-pre-skbbk-2024-10.csv), `51f72dbc…17369c` |
| `ACT4_A1788_FIRST_PHASE_2026_06` | SOCSO | 2026-06 to 2028-05 | Employees' Social Security (Amendment) Act 2026 (Act A1788), Third Schedule, First Phase, Parts I and IV; P.U.(B) 196 appoints 1 June 2026: [Act A1788](https://www.perkeso.gov.my/images/akta/ACT%204/Act_A1788_-_EMPLOYEES_SOCIAL_SECURITY_AMENDMENT_ACT_2026.pdf) (source PDF SHA-256 `289195a4…432fe87c`) | [`act4-a1788-first-phase-2026-06.csv`](../backend/src/main/resources/statutory/act4-a1788-first-phase-2026-06.csv), `27cec871…b350a2` |
| `EIS_ACT800_SECOND_SCHEDULE_2024_10` | EIS | from 2024-10 | Employment Insurance System Act 2017 (Act 800), Second Schedule as amended by Act A1725 (65 rows), effective 1 October 2024 per PERKESO Employer Circular 3/2024: [Act A1725](https://perkeso.gov.my/images/akta/ACT%20800/ACT%20A1725%20%28BI%29_EMPLOYMENT%20INSURANCE%20SYSTEM%20%28AMENDMENT%29%20ACT%202024.pdf) | [`eis-act800-2024-10.csv`](../backend/src/main/resources/statutory/eis-act800-2024-10.csv), `64111b14…b95c68` |
| `PCB_MTD_2026_TABLE_1` | PCB | 2026-01 to 2026-12 | LHDN Specification for Monthly Tax Deduction (MTD) Calculations using Computerized Calculation for 2026 (updated 1 January 2026), normal-remuneration formula and Table 1, Category 1: [specification](https://www.hasil.gov.my/wp-content/uploads/spesifikasi-kaedah-pengiraan-berkomputer-pcb-2026.pdf) | [`pcb-mtd-2026-table-1.csv`](../backend/src/main/resources/statutory/pcb-mtd-2026-table-1.csv), `53b8c14f…0c90c0` |

The full 64-character checksums and the per-table review notes are in the migration. Source links are the maintainers' URLs as recorded on the dates in the review notes; they can move, and the project does not mirror the documents.

## How the application checks the data
- **At startup** the loader ([`StatutoryRuleLoader`](../backend/src/main/java/com/portfolio/hrpayroll/payroll/statutory/StatutoryRuleLoader.java)) computes the SHA-256 of each CSV (line endings normalised to LF, so a Windows checkout does not change it) and compares it with `resource_sha256` in the metadata. It also checks the declared rule id, scheme and format, exact-sen amounts, ordered and contiguous bands, row counts, boundaries and published totals. A mismatch stops the load; nothing is skipped, defaulted or repaired.
- **Historical rows are immutable.** A later schedule is added as a new row for the scheme, so earlier rows, identifiers and checksums never change, and a wage month with no matching version fails instead of falling back to an older table.
- **The employee breakdown names the rule identifiers** a calculation used (Flow 4 in [browser-flows.md](browser-flows.md)), so a saved figure can be traced to its table. Tests: `StatutoryResourceTest` and the calculator tests under `backend/src/test/java/com/portfolio/hrpayroll/payroll/`.

## Check a table yourself
```bash
sha256sum backend/src/main/resources/statutory/*.csv     # on Windows Git Bash too; compare with V10 or the table above
```
The values above were compared with the files on 2026-12-21 and all five matched. (`sha256sum` on a CRLF checkout would differ; the repository's `.gitattributes` keeps these files LF.)

## What the checksums do and do not show
- They show that the file in the repository is the file the metadata names, byte for byte, and that it has the structure the loader expects.
- They do **not** show that the table matches the current official publication. For the SOCSO circular, EIS and PCB sources the review notes say the source PDFs are **not retained in the repository** (the note for the PCB table cites a private research record that is not published), and only the EPF and Act A1788 source documents carry a source-PDF checksum. The EIS table row 37 rests on a reprint text, and the commencement notification of Act A1725 was not located.
- The PCB table covers resident, Category 1 employees with no claims, for tax year 2026 only.
- Rates change: when a new schedule is published, add a new rule version with its own source, checksum and review note, and do not edit an existing row.
