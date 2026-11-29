# Review context: runner protected-path guard and code-only ledger scope

Range: 4abcfe57..0bbaf623, three commits.

Change 1 (6655477d). The unattended issue runner's human-merge list gains
`verification/verification-integrity.md`. Code: `scripts/issue_agent/policy.py`, `HUMAN_FILES`.
Design: `design/issue-automation.md`, the "Human-merge-required" bullet in the path policy section.

Change 2 (9eac3630). Delivery ledger records cover code deliveries only. Skill, instruction, and
documentation deliveries write none. Edited: root `AGENTS.md` (the "Delivery record" row of the document
routes table), `verification/delivery-ledger.md` (the opening sentence and "When to record"), and
`.agents/skills/project-delivery/SKILL.md` (step 4, "Record And Deliver").

Change 3 (0bbaf623). Removes `ledger/2026-11-27-direct-push-protected-paths.json`, the record of a skill-only
delivery. Its review evidence stays on the llm-ledger branch.

Maintainer instructions this session: close the runner gap with a direct push and no pull request; keep
ledger records to code changes and state that rule in the project context for reuse.

Attack surfaces. Read each changed file and the files it names. Do not edit anything.

1. Runner guard. Compare `HUMAN_PREFIXES`, `HUMAN_SUFFIXES`, and `HUMAN_FILES` in
   `scripts/issue_agent/policy.py` with the protected list in `verification/verification-integrity.md`
   ("Protected infrastructure"). Name every protected path the runner could still merge unattended. Check
   that the exact-match `HUMAN_FILES` entry matches git's path, including renames and deletions. Check that
   the design bullet agrees with the code.
2. Ledger scope. Is "code delivery" defined well enough for an agent to apply it? Do the three edited places
   agree? Search every live instruction and skill for requirements to write a ledger record or to record a
   delivery (for example `.agents/skills/*/SKILL.md`, `.agents/skills/project-delivery/references/*.md`,
   `design/*.md`, `verification/*.md`). Report any requirement that still applies to skill or documentation
   deliveries.
3. Record removal. Does anything still refer to `ledger/2026-11-27-direct-push-protected-paths.json`? Does
   deleting it break a script or a report, for example `scripts/process-metrics.py`?
4. Commit bodies. Each governance commit must list the MUST and MUST NOT lines it adds or changes. Check
   each commit body, and check each assurance reason against `.agents/skills/project-delivery/references/assurance.md`.
5. Writing. The wording should be exact, state each rule once, avoid line numbers and commit hashes, and
   avoid restating facts another document owns.

For each finding, give the file, the heading or rule text, a severity (blocking, high, medium, or low), the
evidence, and the smallest fix. If there are no findings, say so.


Output limit: report at most five findings, each under 60 words, and no restated context. If there are no findings, say so in one line.
