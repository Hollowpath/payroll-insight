# Third-party notices

This lists bundled third-party material that is redistributed with the application. Build and runtime library dependencies are
declared in `backend/pom.xml` and `frontend/package.json` and are covered by their own licences.

## Noto Sans fonts (bundled)

| | |
|---|---|
| What | Noto Sans Regular and Noto Sans Bold, embedded as subsets in generated payslip PDFs |
| Version | 2.015 (release tag `NotoSans-v2.015`, published 2024-11-20) |
| Source | The official Noto project: https://github.com/notofonts/latin-greek-cyrillic (release https://github.com/notofonts/latin-greek-cyrillic/releases/tag/NotoSans-v2.015) |
| Files used | `NotoSans/unhinted/ttf/NotoSans-Regular.ttf` and `NotoSans-Bold.ttf` from the release archive, unchanged |
| Licence | SIL Open Font License, Version 1.1 (`backend/src/main/resources/fonts/OFL.txt`, the exact file from the release) |
| Copyright | Copyright 2022 The Noto Project Authors (https://github.com/notofonts/latin-greek-cyrillic); `AUTHORS.txt` and `CONTRIBUTORS.txt` are kept beside the fonts |
| Location | `backend/src/main/resources/fonts/` (classpath `fonts/`); source URLs and hashes in `fonts/SOURCES.txt` |
| Archive SHA-256 | `0c34df072a3fa7efbb7cbf34950e1f971a4447cffe365d3a359e2d4089b958f5` |
| NotoSans-Regular.ttf SHA-256 | `f3961a9cde016d41a4879aecda1474d3a36d6bf54fa0e4643de029cc2248b0e8` |
| NotoSans-Bold.ttf SHA-256 | `87cb2d84472a7d66da659ee47b6cdb9552326e8c128245231f191b6ac72529d9` |
| OFL.txt SHA-256 | `cee9892f9f0cc8fe882c9e9537ee6a89621d86ee7ceaf70b02e2b2b1c25c061a` |

How the fonts are used: `PayslipFonts` reads them from the classpath only and checks each file against the hash above before
use, so a changed or missing file fails closed; PDFBox embeds a subset of each in every PDF, so the PDF never depends on a
font installed on the host. The fonts are not modified or renamed. The OFL permits bundling and embedding in documents; the
licence text and copyright notice are retained with the fonts, and the fonts are not sold by themselves.

Coverage and limit: Noto Sans covers Latin, Greek and Cyrillic. A character it lacks (for example Chinese, Japanese, Korean,
Arabic, Thai, Devanagari, or an emoji) is never replaced, dropped or drawn from another font: the payslip is not issued and its
job stays pending. Supporting those scripts would need additional, separately approved fonts.

## Apache PDFBox

`org.apache.pdfbox:pdfbox` (Apache License 2.0; the version is `pdfbox.version` in `backend/pom.xml`, 3.0.8 on 2026-12-21) renders and embeds the fonts; it is a Maven dependency, not copied into the source tree.
