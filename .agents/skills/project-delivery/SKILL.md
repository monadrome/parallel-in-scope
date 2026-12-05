---
name: project-delivery
description: Deliver repository changes. Use before modifying code, documentation, scripts, skills, or configuration in parallel-in-scope.
---

# Project Delivery

Follow the root `AGENTS.md` task routes and permissions. The steps below own the delivery
sequence; references supply branch-specific rules. Paths and commands are repository-relative.

## Authority And Stops

Work **autonomously**: act first, report after. Autonomy is earned by verification: the
maintainer trusts the output only because every prescribed gate ran and its evidence is in the
report, so never skip, weaken, or self-approve a gate to finish sooner, and report only results
that a command, test, or review actually produced. A change request authorizes the selected route
through delivery, including tests, formatting, documentation/changelog maintenance,
review/fixes, commits, push, and opening the pull request. The maintainer confirms the work at
the end, on the PR or in the completion report, not step by step.

**Decide** every choice the request leaves open, including public API shape, contract
semantics, a concurrency protocol, and the use of low-level concurrency primitives: apply
`design/first-principles.md` and the owning contracts, design for the best end state in `0.x`
(recording breaks in the changelog rather than selecting for compatibility or migration cost),
record the decision and its rejected alternatives in the owning contract or the PR's Decisions
section, and continue. Each decision a maintainer might want to reverse becomes a `Needs
maintainer` item on the PR: a review item stating its effect and how to undo it, not a blocker.
Changes that root Permissions routes through a PR (new dependencies, major upgrades, baseline
changes, workflow edits) take that PR in the same way. Ask before starting only when the request
has no reasonable reading; ask once, then proceed.

Prescribed steps run without asking, including the ones that launch separate agents: review
seats, refactoring-review detectors, and assurance test generation and promotion. A
prescribed gate that cannot complete is recorded `blocked` with its exact cause while the rest of
the work continues; it never waits for permission to run or to be waived.

Every required check, review, and assurance run ends in one **completion disposition**: pass, a
valid skip, or a **terminal blocked handoff**, which is a gate still blocked after the retries
below, recorded with its exact cause under `Needs maintainer` and in the report's watch list, and
keeping its real `blocked` status. Pending, failing, or inconclusive is not a disposition. Every
Done criterion below that asks for a passing gate is also met by a terminal blocked handoff.

**Hard stops**, the only actions left to the maintainer: merging a pull request (only the
documented issue runner merges through its own gates), releases, snapshot tags, merging into
`main`, `mvn deploy`, messages outside the session, deleting others' untracked or out-of-scope
files or commits, and committing secrets. Stop for an unremovable blocker only after the retries
below, and keep finishing independent work. Do not start an unrequested large refactor; record it
as a suggestion. Analysis alone authorizes no edits beyond the documentation sync in the root
`AGENTS.md`.

Retry after addressing the cause, or once for a known transient. Report an unchanged repeated
failure. If the environment denies a prescribed action, report the exact command rather than
working around the denial. After the same user correction twice, propose a preventive rule; a
permission or gate change lands only through a PR that lists it under `Needs maintainer`, and it
cannot widen its originating task.

For a non-mechanical code delivery, track failed required checks, decisions made for the
maintainer, and user corrections as they occur for the ledger.

## Delivery Steps

### 1. Establish The Route And Checkout

Fetch the development line declared in `.agents/project-baseline.json`; start new work there.
Select every applicable root task route and the nearest scoped instructions. Before the first
edit and each commit, check for unfamiliar modified/untracked files, other agents' commits
ahead of the fetched tip, and unexpected branch/HEAD movement. If any appear, follow
[Checkout Isolation](references/workflow.md#checkout-isolation) before proceeding.

**Done:** the checkout is owned, the base is freshly fetched, every applicable route is named,
and required direction/approvals are settled. Reclassify if the task later crosses a gate.

### 2. Implement And Verify Locally

Before editing code or prose, read [conventions](references/conventions.md). For documentation,
instruction, or skill edits, also read [documentation maintenance](references/documentation.md).
Before creating or editing skills, agent instructions, or documents reached through their
pointers, use [writing-for-agents](../writing-for-agents/SKILL.md). For skills with
`agents/openai.yaml`, keep `disable-model-invocation` and `policy.allow_implicit_invocation`
synchronized in both directions; the imported frontmatter-only mechanics do not override this
cross-harness contract. A manual-only subflow may still be read explicitly by its entry workflow,
as in `contract-first-assurance`; do not convert that pattern into autonomous invocation.
Load subject contracts through the root routes; use [commands](references/commands.md) only
for the specialized check or maintenance task being performed.

Read [Local Verification](references/workflow.md#local-verification) for the code/docs branch.
Reproduce defects before fixing them; use the selected route's regression and concurrency gates.
For public API/documented-contract or concurrency routes, apply
[assurance routing](references/assurance.md) and record the run-required or skip-eligible
classification. Required assurance runs in Commit And Review so its report can include the
post-commit review evidence required by its adapter.

**Done:** each requested change and its documentation/changelog obligations are accounted for,
all applicable local checks pass, every required regression is reverse-verified, and the
assurance classification is recorded. Fix change-caused failures before the first commit;
report unrelated failures or blockers.

### 3. Commit And Review

Read [Commit And Preflight](references/workflow.md#commit-and-preflight) before committing.
For code changes, run the project refactoring-review skill after the initial commit and before
independent review; its planner decides applicability and detector scope.

For every non-empty change, read Independent Review in [review](references/review.md).
For a high-risk route, also follow its Adversarial Review section through the project
multi-review skill. Workflow contracts take that full-review route even when Markdown-only.
The reviewer confirms any skip-eligible assurance classification against the complete diff;
a question or disagreement makes the run required. Run required assurance after the initial
commit and collect the independent-review evidence required by its adapter before finalizing
the report. Fix confirmed findings in follow-up commits and apply the review's re-review/stop
and assurance rerun rules.

**Done:** the committed tree passes applicable preflight; the review evidence covers every
changed path, including metadata; any required assurance run has a passing report; every
required review has a completion disposition; and no confirmed blocking finding remains
unresolved. A failed, timed-out, or
unreadable review is blocked, not clean.

### 4. Record And Deliver

For a non-mechanical code delivery, read `verification/delivery-ledger.md` and record the
change after its last implementation/fix commit; commit the ledger alone as
`chore: record delivery <topic>`. Skill, instruction, and documentation deliveries write no
record. Record unknown usage as unknown.

Before pushing, read Current Development Line in [operations](references/operations.md),
including for ordinary development delivery: its push can trigger snapshot publication.
Follow [Delivery And CI](references/workflow.md#delivery-and-ci) for direct delivery, an
existing PR, an external contributor, or the unattended issue runner, as applicable.

**Done:** delivery followed the authorized route, required CI for the pushed tip is terminal
and passing, and every check has its own pass/fail/blocked/inconclusive/skipped status with
a reason for each non-pass. Behavior tests, external consumers, review, mutation coverage, and
assurance are distinct results; any required assurance run has a passing report, and every skip
is independently confirmed. Every required check has a completion disposition; a pending,
failing, or inconclusive one keeps delivery incomplete.

Use the existing dependency-audit, refactoring-review, and multi-review skills only when the
selected route calls for them. Assurance remains a separately versioned bundle whose routing
is owned by [assurance routing](references/assurance.md); this skill must not copy its
algorithms or host-adapter assumptions.

### 5. Report

End with one completion report: the PR or pushed commit, each gate's status with a reason for
every non-pass, and a **watch list**: every decision made on the maintainer's behalf, every
`Needs maintainer` item, and every blocked gate with its cause. For every PR that changes
executable code or test logic under `core/`, also produce the
[review-explainer](../review-explainer/SKILL.md) page and give its path, so the maintainer can
learn the new concepts before reading the diff.

**Done:** the maintainer can confirm or reverse the delivery from the report alone.
