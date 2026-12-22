# AGENTS.md

## Project

Java structured concurrency on Guava `ListenableFuture` and Alibaba `TransmittableThreadLocal`.
See `pom.xml` for versions and `.github/workflows/` for checks. Standalone `blocking-queues` has its own repo.

## Current Development Line <a id="current-development-line"></a>

All new work targets `dev/v0.7.0`, never `main`. Branch and upstream come from `.agents/project-baseline.json`.

- Run `git fetch origin` at start and before each commit and push. Verify [PR ownership](contributing/delivery.md#pr-ownership)
  before preparing changes to an existing PR or its branch.
- If behind, update first. Use `git merge --ff-only` without local commits or
  `git rebase --autostash` onto upstream with local commits. Preserve both sides.
  Stop and report conflicts unless [PR rebase](contributing/delivery.md#pr-rebase) permits resolution.
- Before development-line pushes or release, snapshot or development-line maintenance,
  read Current Development Line in [operations](contributing/operations.md).

**Delivery path** — first match governs the whole change.

1. Require a PR for [protected paths](contributing/delivery.md#separate-branch-or-pr),
   issue runners (local commits only), contributors without write access, introducing or
   changing direct low-level concurrency primitives and all other PR requirements below.
2. Executable code or test logic under `core/` (including the executor wait graph) requires
   a PR with paired docs. Explicit user `ff` waives only this PR rule, never checks or review.
3. Otherwise commit and push directly unless the user requests a PR, names a branch or
   an open PR carries the work. This covers core comments/Javadoc and changes confined
   to agent instructions or delivery rules, including governance contracts.

## Permissions

- Analysis requests authorize only analysis and required documentation sync. Align stale
  docs with code and each other, including Chinese content.
- Use installed tools and dependencies for tests, Java formatting, checks and scoped PIT.
  When deleting retired or replaced tracked files, record where behavior or conclusions live.
- Launch required independent and adversarial reviewers, refactoring-review detectors and isolated
  test generators despite global defaults against delegation.
- Allow patch/minor dependency and plugin upgrades in the three audited POMs under build checks.
  Open a PR with `Needs maintainer` without asking for new dependencies/plugins, major
  upgrades, build JDK or Java 8 baseline changes, `.github/workflows/` or `mkdocs/requirements.txt`.
- Reserve for maintainers deletion of others' untracked or out-of-scope files, full release
  builds, `mvn deploy`, merging any PR, releases, snapshots, merging into `main` and messages
  outside the session. Never commit secrets, `.env`, keys or credentials.

## Context Loading

Read-only questions use matching subject routes only. Before edits (including `ff`), follow
[delivery rules](contributing/delivery.md), applicable Task and Document Routes and scoped
`AGENTS.md` files. Untracked contributor workflows and review tools must satisfy tracked gates.

Implementers including production fixers see only pass/fail for checks that could expose
hidden tests. Never read the suite, reports or failure output or change production to satisfy
hidden tests. On hidden failure block pushes, report the step and follow
[automatic recovery](contributing/delivery.md#hidden-contract-recovery).

## Task Routes

Minimize scope. Apply all matching routes and take the stricter gate. Stop and reclassify at new gates.

- **Mechanical, non-behavioral one-file edit** — narrow check, commit and lightweight independent review.
- **Docs/site only** — Local Verification documentation checks and lightweight independent review.
- **Reproducible defect** — reproduce failure first, fix cause, add regression test and reverse-verify.
- **Build/dependencies** — run `python3 scripts/check-dependency-updates.py`, `mvn test` and
  the local runtime-consumer matrix.
- **Public API, documented contracts (including governance/workflows) or new mechanisms** —
  apply Design Decisions and contract-derived verification. Require a PR unless confined
  to agent instructions or delivery rules.
- **Cancellation, interruption, deadlines, visibility, context propagation, executor binding
  or queue behavior** — state invariants and interleavings, test every race with shared fixtures,
  run registered race checks and the full suite. Require adversarial review and contract-derived verification.
- **Release, snapshot, merge into `main` or issue-runner delivery** — follow Permissions or the runner's
  `design/issue-automation.md` route exclusively.

Where applicable, decide before the initial commit whether to run
[contract-derived verification](contributing/delivery.md#contract-derived-verification)
or document a reviewable skip.

## Design Decisions

**Enforce what we know, diagnose what we suspect, and delegate what we don't control.**

Apply this [principle](design/first-principles.md) throughout. Preserve contracts. Prefer code, tests or checkers
for enforceable rules and minimize guidance for judgment calls. Trace callers and shared mechanisms.
Weigh correctness, API coherence, maintenance, user safety, convenience and shifted complexity.
Prefer parameterizing existing mechanisms. Explain tradeoffs and separate unrelated improvements.

- Before new capabilities, public APIs, documented contracts or mechanisms, apply the full
  principles and owning contract. Record decisions and rejected alternatives there.
  Update settled contracts. Only multi-PR redesigns need proposals. For workflow/governance
  contracts, session direction or `Needs maintainer` replaces a proposal.
- List API, contract and mechanism decisions under `Needs maintainer` in PRs. For changes
  confined to agent instructions or delivery rules, record decisions in the commit body
  and `Needs maintainer` items in the delivery report.
- Before introducing or changing direct low-level primitives (`Thread.interrupt()`, `synchronized`),
  use `refactoring-review/lenses/concurrency.md`'s ladder. In PR Decisions explain why higher-level
  options fail, the mechanism and risks. Flag under `Needs maintainer`.

### Exploratory Design Loading

Before generating options for large refactors, removals or dependency redesigns, follow
[evidence order](contributing/delivery.md#exploratory-design-loading). Start fixes and
behavior preservation with reproduced behavior and contracts.

## Key Conventions

Read [conventions](contributing/conventions.md) for code/prose implementation and review.
Before docs or instruction edits (including Chinese), read [documentation maintenance](contributing/documentation.md)
including Documentation Audiences.

## Issue Tracking <a id="issue-tracking"></a>

For issue/PR maintenance or public API/contract proposals read Issue Tracking in
[operations](contributing/operations.md). External contributors also follow `CONTRIBUTING.md`.

## Document Routes

Follow matching subject routes. Live contracts govern behavior. Proposals and analysis are advisory.

| Subject | Read when relevant |
|---|---|
| Execution engine, cancellation, groups, context, extensions, proposals | `design/AGENTS.md` summaries |
| Core architecture, token binding, prepared task views, interruption | `core/AGENTS.md` |
| New capability/tradeoff or reopening rejected direction | `design/first-principles.md`, `design/decision-log.md`, `docs/zh/design/philosophy.md`, `docs/zh/design/idea-graveyard.md` |
| ADR rationale or boundary decision | `adr/AGENTS.md` and subject-linked ADRs; live behavior contracts take precedence except ADR-owned boundaries |
| Refactoring-review | `refactoring-review/AGENTS.md`; detectors read assigned lenses only |
| Races or ordering claims | `verification/race-claims/README.md`; run `python3 scripts/check-race-claims.py` for registered claims |
| Lincheck tests | `verification/lincheck.md` before changing `*LincheckTest` |
| Executable production, mutation-relevant tests/helpers, build/PIT configuration or PIT investigation | Read `verification/pit.md` before selecting scope or reporting completion |
| SpotBugs | Read `verification/spotbugs.md` before selecting or running the audit |
| User-facing behavior | Follow `docs/AGENTS.md`; update `docs/en/user-guide.md`; quickstart lives in `docs/{en,zh}/user-guide.md#quickstart` |
| Demo and integrations | Follow `demo/AGENTS.md` or `integrations/AGENTS.md`. The `integrations/` module sits outside the default Maven reactor. CI runs selected integration tests in `metrics-e2e`. |
| Runtime metrics, `micrometer/` and `e2e/` | Read the [observability contract](design/task-group-observability%2Dand-verification.md) §§10.3–10.4 and follow [standalone setup and checks](contributing/commands.md#runtime-metrics). |
| Site pages | `mkdocs/mkdocs.yml` navigation, locales, redirects when adding/renaming/moving docs pages |
| Planned release | [Release checks](contributing/operations.md#release-verification-questions) |
| Site migration | [Migration deadline and comparison criteria](contributing/operations.md#site-migration) |
| Performance or executor identity probes | [Measurement questions](verification/benchmarks/README.md#measurement-questions) |
| Reopening a deferred design or historical probe | [Deferred questions](design/decision-log.md#deferred-questions) |
| Issue automation | `design/issue-automation.md` before changing the runner, labels, or issue workflows |
| Workflow metrics | `verification/delivery-ledger.md` for requested evaluations, historical reports or changes to the metrics tooling |
| Static gates | For changes or findings read [static policy](verification/static-policy.md), including delivery classification |
| Java convention gate | `verification/java-conventions.md` for changes or findings |
| Verification integrity | `verification/verification-integrity.md` for test/infrastructure changes or findings |

For design work check `git status --short design/` and follow documentation maintenance
before committing or retiring drafts.

## Commands

Run [route-specific commands](contributing/commands.md) from the repository root.

## Independent Review

Before delivery, someone other than the author reviews every nonempty diff including metadata.
Agent authors require a different model family. If unavailable, use a maintainer-authorized
fallback within its approved scope without asking again. Each fallback reviewer must use a
fresh read-only session and a model distinct from the author's and every other reviewer's.
Preserve the required reviewer count, strength and coverage.
For code, run refactoring review first.
Block failed, timed-out or unreadable reviews. Fix confirmed findings in follow-up commits
and re-review.

## Adversarial Review <a id="adversarial-review"></a>

For public API, documented contracts, concurrency/security-sensitive work, workflow contracts
and other high-risk changes, also require a reviewer to challenge invariants, interleavings
and contract claims after the initial commit.

## Verification And Completion <a id="verification-and-completion"></a>

Follow [delivery rules](contributing/delivery.md) over local defaults through cleanup.
Complete local checks, reviews and delivery. Each gate must pass, have a valid skip or
remain externally blocked after retry. Fix introduced failures. Report blockers with causes
and decisions made for maintainers. Skip metrics, ledger records and review archives unless
explicitly requested for scoped workflow evaluation. Wait for remote CI only on request.
