<!--
Thanks for contributing! First time here? Please read CONTRIBUTING.md first:
external contributions beyond the trivial list need an issue before a pull
request.
-->

## Summary

<!-- What changed and why — explain the motivation, not the file list.

If this PR adds or changes a public API or a documented contract, the summary
must carry the concrete rationale: the best code a user can write today, the
same code with the change applied, and the failure mode the change removes.
When no issue is linked, this description is the only record of the decision —
make it self-contained. -->

## New

<!-- Each feature, concept, convention, or workflow this PR adds that the base
branch lacks, one line each: what it is, where it is defined, and who it
affects (maintainers, contributors, agents, or library users). Write `None` when
nothing is new. Reviewers read this before the diff. -->

## Related issue

<!--
`Closes #NN` when this PR completes the issue, `Refs #NN` when it is one step
of it. Issues are opt-in (see AGENTS.md, "Issue Tracking"): maintainer-driven
work may omit this, but then the Summary above must stand alone as the record.
-->

Closes #

## Verification

<!-- List the commands you actually ran and their results. Documentation-only
changes don't need Java tests — delete the rows that don't apply and say so. -->

| Command | Result |
|---|---|
| `mvn test` | |
| `mvn spotless:apply` | |

<!-- For applicable changes, follow verification/pit.md. Record the PIT command,
production/test scope and rationale, raw status counts, report location, and
dispositions with evidence. If PIT is skipped, give the applicability reason.

When the routes require them (contributing/delivery.md), add a row for the
refactoring review (its run report and dispositions) and one for
contract-derived verification (its verdict, or `assurance: SKIPPED` with the
changed scope and the semantic reason). -->

## Breaking changes

<!--
The 0.x line accepts breaking changes with a documented rationale. If this PR
renames or alters a public API or a documented contract, add a self-contained
entry to the Unreleased section of CHANGELOG.md in the same PR: what breaks and
what to do instead. The project maintains no separate migration guides.

CI checks the signatures: the build job's "Check public API changes against the
merge base" step fails when a public or protected member of a public type is
removed or its signature changes and this PR adds no visible text to Unreleased in CHANGELOG.md.
Additions pass and are listed in the job summary. Behavior and contract changes
are invisible to that check and still need the entry.
-->

- [ ] No breaking changes
- [ ] Breaking changes, rationale in the summary; changelog entry updated
