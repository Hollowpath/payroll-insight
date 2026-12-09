# Collaboration playbook

This project is built with a three-party workflow: **Claude Code** implements, **Codex** reviews and plans without editing
application files, and the **human owner** keeps authority over the repository, GitHub settings and every AWS action. The
separation is a working process, not an assurance. It does not replace automated tests or human judgment, and an agent's report
is not verification by itself.

## Boundaries
- Claude edits files and runs local checks. Codex reads, plans and reviews. The owner creates the repository and handles staging,
  commits, pushes, GitHub settings and AWS. No agent mutates Git, GitHub settings or AWS without explicit owner authorization.
- Preserve approved scope, local behavior, existing local data and unrelated uncommitted work.
- Confirmed product decisions are not changed by implementation work. Unresolved policies are isolated and reported as
  decisions needed, not silently chosen.
- Never print, log, commit or compare live credentials. Use synthetic data only.

## Keeping work focused and token-efficient
- Read each standing document once per chat; inspect targeted files and diffs rather than re-exploring.
- Pick the smallest coherent outcome. Add abstractions only for demonstrated needs.
- Prompts state the outcome, non-obvious acceptance criteria and validation scope; they do not repeat standing rules.
- Run the checks the change justifies. Do not re-run passing checks on an unchanged tree; run broad checks at integration points.
- Reviews and reports are brief: findings, failures, blockers and material deviations, not narration or file lists.

## Evidence
- Separate what was run (command, date, result) from what an agent reported. Browser observations by an agent are labelled
  as such. A GitHub workflow is not described as passing until its run has been inspected.
- Planned or deferred work is labelled as such; unbuilt features are not described as present.

## Handoff
Report completed outcome, checks actually run, open findings and the next justified outcome, then stop for review.
