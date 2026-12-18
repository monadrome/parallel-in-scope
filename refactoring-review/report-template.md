# Refactoring-Review Report Template

The main agent writes `report.md` in the run directory with these sections. Keep every disposition,
including rejections: the reasons are what a later run needs.

```markdown
# Refactoring review: <topic>

- Base / behavior head: <base sha> / <head sha>
- Plan: <mode>, <agent count> detectors, lenses <ids>; uncovered: <none or list>
- Rules read from: <base | head (absent at base)>
- Implementer model: <model id> (<family>)
- Evaluation: `gray-evaluation` complexity evidence is advisory and does not change pass/fail gates.

## Detectors

| Agent | Lenses | Reviewer | Model (served) | Family differs | Status | Findings |
|---|---|---|---|---|---|---|

Status is completed, rerun-completed, or blocked (with the failure); blocked is never empty.
Model is the pinned model and, when the CLI routes through a gateway, the model that served it.
Use `not applicable` for a human author. For an agent author, Family differs is
`yes`, `no`, or `unknown`. For every
[reviewer fallback](../contributing/delivery.md#reviewer-fallback), even a `yes`, report
the reason, any shared family or exact model match, isolation and coverage. Explain
`unknown` and mark that detector blocked. An unverified, unpinned or unseated detector
also remains blocked until replaced or successfully rerun.

## Dispositions

| Merged id | Rule | Symbol | Tier (detector -> final) | Disposition | Reason |
|---|---|---|---|---|---|

Disposition is one of:
- applied: landed in a refactor commit (name it)
- rejected: wrong, suppressed by a higher source (cite it), or already rejected in
  `design/decision-log.md` or `docs/zh/design/idea-graveyard.md`
- deferred: T2 or over a stop rule; give the destination (subject guide, proposal, open item)
- review: a removal something can reach (a lens `D` T2 such as a reachable fallback), so a behavior
  change rather than a refactoring; passed to code review as an attack surface with its trigger
- reverted: applied, then undone because verification failed or a test assertion had to change

## Verification

One status per check (pass, fail, blocked, inconclusive, skipped) with a reason for every non-pass:
spotless, targeted tests, full `mvn test`, `check-race-claims.py` (T1 concurrency items),
`refactoring-review verify`, PIT applicability per `verification/pit.md`.

## Proposed checks

Mechanizable findings and the deterministic check each one should become.

## Handoff to code review

- Review range: <base>..<HEAD>; refactor commits: <shas>
- Attack surface: behavior preservation of each refactor commit, plus each applied T1 item
- Settled findings code review should not re-raise: <merged ids>
```
