# AGENTS.md

## Project

**parallel-in-scope** is a Java structured-concurrency toolkit built on Guava `ListenableFuture`
and Alibaba `TransmittableThreadLocal`. Build and dependency versions live in `pom.xml`;
executable verification commands live in `.github/workflows/`.
The standalone `blocking-queues` implementation and tests belong to its separate repository.

## Current Development Line <a id="current-development-line"></a>

- All new work targets `dev/v0.7.0`, including agent pull requests. Only an explicitly
  requested [rollover](contributing/operations.md#development-line-rollover) targets the
  next line before the baseline moves. Never develop on `main`.
- `.agents/project-baseline.json` is the checked source for the development line and upstream.
- Run `git fetch origin` at task start, before each commit, and before each push.
  Before preparing changes to an existing PR or its branch, verify
  [PR ownership](contributing/delivery.md#pr-ownership).
- If the local branch is behind its upstream, update it before continuing. Use
  `git merge --ff-only` without local commits, otherwise `git rebase --autostash` onto the
  upstream. Stop and report conflicts unless the
  [PR rebase rule](contributing/delivery.md#pr-rebase) authorizes resolving them in the PR's
  own commits. Never discard either side.
- Before any development-line push, or release/snapshot/development-line maintenance, read
  Current Development Line in
  [operations](contributing/operations.md): publication safeguards,
  release/example versions, and default-branch maintainer actions.

**Delivery path** — use the first match for the whole change.

1. Require a PR for [protected paths](contributing/delivery.md#separate-branch-or-pr),
   issue-runner work, contributors without write access and changes requiring a PR under
   Permissions or Task Routes. Introducing or changing a direct low-level concurrency
   primitive also requires a PR (Design Decisions).
   Runner agents commit locally only.
2. Executable code or test logic under `core/` (including the executor wait graph) goes
   through a PR with its paired docs. Only an explicit user `ff` replaces this rule's PR
   with direct delivery. It waives no other PR requirement, check or review.
3. Otherwise commit and push directly unless the user requests a PR, names a branch or an
   open PR carries the work. This includes docs, Javadoc/comment-only core edits, unprotected
   scripts, `demo/`, `integrations/`, build files and changes confined to agent instructions
   or delivery rules, even governance contracts.

## Permissions

- An analysis request authorizes analysis only. The sole standing exception is documentation
  sync. Update stale docs to match code and each other, including existing Chinese content.
- Use the existing toolchain and installed dependencies for local tests, Java formatting,
  repository checks and PIT under its contract. You may delete tracked files retired or replaced by
  the change if you record where their behavior or conclusions live.
- Launch required independent and adversarial reviewers, refactoring-review detectors and
  isolated test generators. This authorization overrides a global default against delegation.
- Patch/minor dependency or plugin upgrades in the three audited POMs are authorized subject
  to the Dependency/build checks.
- Use a PR with `Needs maintainer` without asking first for new dependencies/plugins, major
  upgrades, build JDK or Java 8 baseline changes, `.github/workflows/` or `mkdocs/requirements.txt`.
- Reserve for the maintainer deletion of others' untracked or out-of-scope files, full release
  builds, `mvn deploy`, merging any PR, releases, snapshots, merging into `main` and messages
  outside the session. Never commit secrets, `.env`, keys or credentials.

## Context Loading

Read-only questions use matching subject routes only. For every modification, including
`ff`, select Task Routes and read the applicable [delivery rules](contributing/delivery.md)
before editing. Load matching Document Routes and scoped `AGENTS.md` files, following only
triggered pointers. Contributors supply untracked workflows and review tooling. All must
satisfy the tracked gates.

Implementation and production-fixing agents keep `verification/contract-tests/` unread by default.
Only assurance promotion, independent review and maintenance may load it under
`verification/contract-tests/AGENTS.md`.
Committed-tree preflight may run the hidden-contract CI job and `scripts/check-contract-tests.py`
without loading the suite. Use only each step's pass/fail status. On failure, do not read its
failure output, reports, or sources, and do not change code to satisfy it; stop before pushing
and report the failing step for those scoped routes.

## Task Routes

Choose the smallest sufficient change. Apply every matching row, taking the stricter gate.
Stop and reclassify when scope crosses a gate.

| What changes? | Required action |
|---|---|
| Mechanical, non-behavioral one-file edit | Narrow check, commit and lightweight independent review. No proposal or full adversarial review on this route alone. |
| Documentation/site only | Documentation checks in Local Verification and lightweight independent review. |
| Reproducible defect | Reproduce a failing case first, fix the cause, add a regression test and reverse-verify. |
| Dependency/build | Run `python3 scripts/check-dependency-updates.py`, `mvn test` and the local runtime-consumer matrix. Apply Permissions for PRs. |
| Public API, documented contract (including workflow/governance) or new mechanism | Apply Design Decisions and contract-derived verification. Require a PR unless confined to agent instructions or delivery rules. |
| Cancellation, interruption, deadline, visibility, context propagation, executor binding or queue behavior | State invariants and interleavings, test every race with shared fixtures, run registered race checks and the full suite. Compilation or one green run cannot prove race safety. Require adversarial review and contract-derived verification. |
| Open a new development line | Follow [development-line rollover](contributing/operations.md#development-line-rollover) before creating the branch. Apply all routes for the files carried over. |
| Release, snapshot, merge into `main` or issue-runner delivery | Follow Permissions or the runner's `design/issue-automation.md` route exclusively. |

For either route requiring [contract-derived verification](contributing/delivery.md#contract-derived-verification),
decide before the initial commit whether to run or document a reviewable skip.

## Design Decisions

Prefer enforcing invariants in code, tests or checkers first. Keep comments, rules, agent
instructions and skills minimal where judgment remains. Preserve explicit behavioral contracts.

Trace callers and shared mechanisms within scope. Weigh correctness, API coherence,
maintainability and user safety and convenience across the structured-concurrency path,
including complexity transferred to callers or other components. Prefer parameterizing
existing mechanisms. Explain material tradeoffs and report unrelated improvements separately.

- Before implementing a new capability, public API, documented contract or new mechanism,
  apply `design/first-principles.md` and the owning contract. Record decisions and rejected
  alternatives there under documentation maintenance. Update the live contract directly for
  settled, immediate work. Only multi-PR redesigns need proposals.
- For API, contract and mechanism changes list decisions under `Needs maintainer` in the PR.
  For workflow/governance contracts, session direction or a `Needs maintainer` entry replaces
  a proposal. For changes confined to agent instructions or delivery rules, record decisions
  in the commit body and `Needs maintainer` items in the delivery report.
- Before introducing or changing a direct low-level concurrency primitive (`Thread.interrupt()`,
  `synchronized`), use the ladder in `refactoring-review/lenses/concurrency.md`. In PR Decisions
  explain why higher-level alternatives are insufficient, the mechanism and risks. Flag it under
  `Needs maintainer` for confirmation at PR review.

### Exploratory Design Loading

For option generation in a large refactor, removal, or dependency redesign, start with the
requested end state, explicit requirements, first principles, and live correctness/safety
invariants. Treat current APIs and implementations as candidates for change, not defaults that
a proposal must preserve.

Load current-usage and historical-preference evidence for candidate evaluation, after options
exist: usage examples and selling points, implementation/test structure, adoption and migration
costs, and historical rejection records. Scoped `AGENTS.md` files own directory-specific timing.
Before recommending or implementing, account for every affected user-visible behavior, document,
test, and migration path. Existing usage informs the impact assessment but does not veto a better
`0.x` design; unknown usage remains unknown.

Defect fixes and behavior-preservation requests treat reproduced behavior and its contracts as
requirements from the outset. A blanket documentation ban is rejected: deferred evidence is
mandatory before a decision.

## Key Conventions

For implementation or review of code or prose read [conventions](contributing/conventions.md).
Before editing documentation or instructions, including existing Chinese content, read
[documentation maintenance](contributing/documentation.md), including Documentation Audiences.

## Issue Tracking <a id="issue-tracking"></a>

For issue/PR maintenance or a public API/contract proposal, read Issue Tracking in
[operations](contributing/operations.md); external contributors
also follow `CONTRIBUTING.md`. The optional issue runner follows `design/issue-automation.md`.

## Document Routes

Follow each matching document's subject routes.

| Subject | Read when relevant |
|---|---|
| Execution engine, cancellation, groups, context, extensions, proposals | `design/AGENTS.md`: match summaries; current contracts govern behavior; proposals/analysis do not |
| Core architecture, token binding, prepared task views, interruption | `core/AGENTS.md` |
| New capability/tradeoff or reopening rejected direction | `design/first-principles.md`, `design/decision-log.md`, `docs/zh/design/philosophy.md`, `docs/zh/design/idea-graveyard.md` |
| ADR rationale or boundary decision | `adr/AGENTS.md` and subject-linked ADRs; live behavior contracts take precedence except ADR-owned boundaries |
| Refactoring-review | `refactoring-review/AGENTS.md`; detectors read assigned lenses only |
| Races or ordering claims | `verification/race-claims/README.md`; run `python3 scripts/check-race-claims.py` for registered claims |
| Lincheck tests | `verification/lincheck.md` before changing `*LincheckTest` |
| PIT or SpotBugs | `verification/pit.md` or `verification/spotbugs.md` before selecting/running the respective scope |
| User-facing behavior | Follow `docs/AGENTS.md`; update `docs/en/user-guide.md`; canonical dev quickstart is `docs/{en,zh}/quickstart.md` |
| Demo/integrations | Their scoped `AGENTS.md`; integrations is standalone, outside root tests/CI |
| Site pages | `mkdocs/mkdocs.yml` navigation, locales, redirects when adding/renaming/moving docs pages |
| Planned release | [Release checks](contributing/operations.md#release-verification-questions) |
| Site migration | [Migration deadline and comparison criteria](contributing/operations.md#site-migration) |
| Performance or executor identity probes | [Measurement questions](verification/benchmarks/README.md#measurement-questions) |
| Reopening a deferred design or historical probe | [Deferred questions](design/decision-log.md#deferred-questions) |
| Issue automation | `design/issue-automation.md` before changing the runner, labels, or issue workflows |
| Workflow metrics | `verification/delivery-ledger.md` for requested evaluations, historical reports or changes to the metrics tooling |
| Java convention gate | `verification/java-conventions.md` when changing the gate or diagnosing a finding |
| Verification integrity gate | `verification/verification-integrity.md` when changing tests or verification infrastructure, or diagnosing a finding |

For design work, check `git status --short design/` for uncommitted analysis and follow the
analysis/proposal lifecycle in documentation maintenance before committing or retiring drafts.

## Commands

Run route-specific checks from the repository root. Use the [command reference](contributing/commands.md)
for test selection, formatting, checks, static analysis, metrics and remote CI.

## Independent Review

Every non-empty change gets a fresh, read-only reviewer other than its author. Cover the
complete diff, including metadata. For agent-authored work prefer reviewers from different
model families. If they cannot meet the review requirements, follow the
[reviewer fallback](contributing/delivery.md#reviewer-fallback). Run refactoring review first
for code changes. Fix confirmed findings in follow-up commits and re-review them.

## Adversarial Review <a id="adversarial-review"></a>

Public API, documented-contract, concurrency/security-sensitive, workflow-contract, and other
high-risk changes also get an adversarial review after the initial commit: a reviewer tries to
break the stated invariants, interleavings, and contract claims rather than read for style.
For executable production, mutation-relevant test/helper, build/PIT configuration changes, or
investigation of a PIT result, read `verification/pit.md` before selecting scope or reporting
completion.

## Verification And Completion <a id="verification-and-completion"></a>

Complete the applicable local checks, reviews and delivery steps. Only a pass or a valid
skip satisfies a required gate. Follow [blocked delivery](contributing/delivery.md#blocked-delivery)
for unresolved gates. Fix failures caused by the change and name each decision made on
the maintainer's behalf.

Local workflow defaults yield to [delivery rules](contributing/delivery.md) through cleanup.
Skip metrics, ledger records and review archives unless explicitly requested for a scoped
workflow evaluation. Finish direct pushes and PRs without waiting for remote CI unless
the user requests a watch.
