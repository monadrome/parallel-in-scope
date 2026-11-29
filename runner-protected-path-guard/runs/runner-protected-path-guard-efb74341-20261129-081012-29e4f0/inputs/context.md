# Review context, round 2: fix commit for the runner guard and code-only ledger scope

Range for this round: 0bbaf623..efb74341, one commit that defines "code delivery" in
verification/delivery-ledger.md and qualifies a tracking line in the project-delivery skill.

Settled round-1 findings:
- "Code delivery" was used but never defined (P3). Fixed by efb74341: the definition is in
  verification/delivery-ledger.md, "When to record".
- The project-delivery skill's tracking line applied to every delivery (P3). Fixed by efb74341: it now
  begins "For a code delivery".
- The runner guard for verification/verification-integrity.md has no regression test (P2). Open, with this
  disposition: the test would live in scripts/issue_agent/tests/test_policy.py, a CODEOWNERS-protected path
  that an agent may not push. The maintainer will add it. Do not re-raise this finding.

Report only issues the fix commit introduces or leaves wrong in the wording. Read the whole
"When to record" section and the step 4 text, not only the changed lines. Do not edit files.
If there are no findings, say so in one line.
