# Review context, round 3: wording fixes for the code-only ledger rule

Range for this round: efb74341..HEAD, one commit. It fixes three conflicts found in round 2: the assurance
reference required a ledger note for every skip-eligible delivery; the tracking line applied to mechanical code
deliveries; and the definition of a code delivery omitted CI configuration and demo scripts.

Settled findings, do not re-raise: the runner guard has no regression test (protected path; the maintainer adds
it). The earlier "code delivery" wording findings are fixed.

Check that the whole ledger rule now agrees across verification/delivery-ledger.md ("When to record"),
AGENTS.md (the "Delivery record" routes row), .agents/skills/project-delivery/SKILL.md (step 4 and the tracking
line), and .agents/skills/project-delivery/references/assurance.md. Report only issues that remain or that this
commit introduces.

Output limit: at most five findings, each under sixty words. If there are no findings, say so in one line.
Do not edit files.
