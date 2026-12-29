# AGENTS.md

## Project

Java structured concurrency on Guava `ListenableFuture` and Alibaba `TransmittableThreadLocal`.
See `pom.xml` for versions and `.github/workflows/` for checks. Standalone `blocking-queues` has its own repo.

## Current Development Line <a id="current-development-line"></a>

All new work targets `dev/v0.7.0`, never `main`. Branch and upstream come from `.agents/project-baseline.json`.

Start from the current upstream and preserve others' work. Follow
[checkout and synchronization](contributing/delivery.md#checkout-isolation) and verify
[PR ownership](contributing/delivery.md#pr-ownership) before preparing changes to an existing PR or its branch.

**Delivery path** — first match governs the whole change.

1. Require a PR for [protected paths](contributing/delivery.md#separate-branch-or-pr),
   issue runners (local commits only), contributors without write access, introducing or
   changing direct low-level concurrency primitives and all other PR requirements below.
2. Executable code or test logic under `core/` (including the executor dependency graph) requires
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
- Allow patch/minor dependency and plugin upgrades under build checks in `pom.xml`,
  `demo/pom.xml` and `verification/maven-central-consumer/pom.xml`.
  Open a PR with `Needs maintainer` without asking for new dependencies/plugins, major
  upgrades, build JDK or Java 8 baseline changes, `.github/workflows/` or `mkdocs/requirements.txt`.
- The delivery path authorizes opening the required PR and maintaining the description
  of an [assigned PR](contributing/delivery.md#pr-ownership). Separate comments, review
  replies and other external messages require explicit maintainer authorization.
- Reserve for maintainers deletion of others' untracked or out-of-scope files, full release
  builds, `mvn deploy`, merging any PR, releases, snapshots and merging into `main`.
  Never commit secrets, `.env`, keys or credentials.

## Context Loading

Read-only questions use matching subject routes only. Before edits (including `ff`), follow
[delivery rules](contributing/delivery.md), all matching Task and Document Routes and scoped
`AGENTS.md` files. Untracked contributor workflows and review tools must satisfy tracked gates.

Implementers and production fixers receive only pass/fail from hidden checks. Keep the
suite, raw reports and failure output isolated. On failure, report the step and stop pushes.
Follow [hidden contract recovery](contributing/delivery.md#hidden-contract-recovery)
for remediation and the limited draft exception.
Only a scoped maintainer may separately provide the public contract summary defined there.
Base production fixes on the public contract and independent reproduction.

## Task Routes

Minimize scope. Apply the strictest applicable [local checks](contributing/delivery.md#local-verification)
and reclassify when scope changes.

- **Public API, documented contracts (including governance and workflows) or new mechanisms** —
  apply Design Decisions. Require a PR unless confined to agent instructions or delivery rules.
- **Concurrency** — include cancellation, interruption, deadlines, visibility, context propagation,
  executor binding and queue behavior, even when the public API stays unchanged.
- **Release, snapshot, merge into `main` or issue-runner delivery** — follow Permissions or the runner's
  `design/issue-automation.md` route exclusively.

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

Live contracts govern behavior. Proposals and analysis are advisory.

| Subject | Read when relevant |
|---|---|
| Execution, cancellation, groups, context, extensions, diagnostics, boundaries or proposals | [Contracts by topic](design/AGENTS.md) |
| Core architecture, token binding, prepared task views, interruption | `core/AGENTS.md` |
| New capability/tradeoff or reopening a rejected direction | Start with [first principles](design/first-principles.md) and the [subject contract](design/AGENTS.md). Evaluate candidates against `docs/zh/design/philosophy.md` and `docs/zh/design/idea-graveyard.md` in [evidence order](contributing/delivery.md#exploratory-design-loading). |
| Testing strategy, concurrency fixtures or JUnit baseline | [Test design](verification/testing.md) |
| Refactoring-review | [Review roles](refactoring-review/AGENTS.md). Detectors follow the [reading order](refactoring-review/detector-brief.md) and use only their assigned lenses. |
| Races, ordering claims or changes to registered tests and fixtures | [Race verification](verification/race-claims/README.md), [evidence checks](contributing/delivery.md#scope-gates) and the concurrency route |
| Lincheck tests | `verification/lincheck.md` before changing `*LincheckTest` |
| Executable production, mutation-relevant tests/helpers, build/PIT configuration or PIT investigation | Read `verification/pit.md` before selecting scope or reporting completion |
| SpotBugs | Read `verification/spotbugs.md` before selecting or running the audit |
| User-facing behavior | Follow `docs/AGENTS.md`; update `docs/en/user-guide.md`; quickstart lives in `docs/{en,zh}/user-guide.md#quickstart` |
| Demo and integrations | Follow `demo/AGENTS.md` or `integrations/AGENTS.md`. The `integrations/` module sits outside the default Maven reactor. CI runs selected integration tests in `metrics-e2e`. |
| Runtime metrics, `micrometer/` and `e2e/` | Use [observability and timing contracts](design/AGENTS.md#executors-and-diagnostics) and follow [standalone setup and checks](contributing/commands.md#runtime-metrics). |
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

Every nonempty diff, including metadata, requires [independent review](contributing/delivery.md#review).
Agent authors require a different model family unless a maintainer-authorized fallback applies.

## Adversarial Review <a id="adversarial-review"></a>

Public APIs, documented contracts (including workflows), concurrency, security and other high-risk
changes also require [adversarial review](contributing/delivery.md#review).

## Verification And Completion <a id="verification-and-completion"></a>

Follow [delivery rules](contributing/delivery.md) through cleanup. Required gates must pass or
have a valid skip. Local scope never reduces CI coverage, review requirements or merge gates.
