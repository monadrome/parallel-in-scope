# AGENTS.md

## Project

Java structured concurrency on Guava `ListenableFuture` and Alibaba `TransmittableThreadLocal`.
See `pom.xml` for versions and `.github/workflows/` for checks. Standalone `blocking-queues` has its own repo.

## Current Development Line <a id="current-development-line"></a>

All new work targets `dev/v0.7.0`, never `main`. Branch and upstream come from `.agents/project-baseline.json`.

Start from the current upstream and preserve others' work. Follow
[checkout and synchronization](contributing/delivery.md#checkout-isolation) and verify
[PR ownership](contributing/delivery.md#pr-ownership) before preparing changes to an existing PR or its branch.

Use the [ordered delivery path](contributing/delivery.md#delivery-path) before edits.
Protected paths, executable core changes and direct concurrency primitives have PR
requirements. An explicit `ff` waives only the executable-core PR rule.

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

For questions load only matching subject routes. Before edits (including `ff`),
follow [delivery rules](contributing/delivery.md), all matching routes below and scoped
`AGENTS.md` files. Tracked gates apply to every contributor workflow.

Implementers and production fixers receive only step status from hidden checks.
Isolate suites, reports and diagnostics. On failure stop pushes and follow
[hidden recovery](contributing/delivery.md#hidden-contract-recovery).
Only a scoped maintainer may provide the permitted public summary.
Reproduce against the public contract before production fixes.

## Task Routes

Minimize scope and apply the strictest [applicable checks](contributing/delivery.md#local-verification).
Reclassify scope changes. Decide [assurance](contributing/delivery.md#contract-derived-verification)
before committing.

- **Public API, documented contracts (including governance and workflows) or new mechanisms** —
  apply Design Decisions.
- **Concurrency** — include cancellation, interruption, deadlines, visibility, context propagation,
  executor binding and queue behavior, even when the public API stays unchanged.
- **Release, snapshot, merge into `main` or issue-runner delivery** — follow Permissions or the runner's
  `design/issue-automation.md` route exclusively.

## Design Decisions

**Enforce what we know, diagnose what we suspect, and delegate what we don't control.**

Apply [first principles](design/first-principles.md) throughout. Preserve contracts,
trace callers and shared mechanisms, and separate unrelated improvements.

- Before new capabilities, public APIs, documented contracts or mechanisms, apply the
  owning contract. Record decisions and rejected alternatives there.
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
| New capability/tradeoff or reopening a rejected direction | Evaluate candidates against `docs/zh/design/philosophy.md` and `docs/zh/design/idea-graveyard.md` in [evidence order](contributing/delivery.md#exploratory-design-loading). |
| Testing strategy, concurrency fixtures or JUnit baseline | [Test design](verification/testing.md) |
| Refactoring-review | [Review roles](refactoring-review/AGENTS.md). Detectors follow the [reading order](refactoring-review/detector-brief.md) and use only their assigned lenses. |
| Races, ordering claims or changes to registered tests and fixtures | [Race verification](verification/race-claims/README.md), [evidence checks](contributing/delivery.md#scope-gates) and the concurrency route |
| Lincheck tests | `verification/lincheck.md` before changing `*LincheckTest` |
| Executable production, mutation-relevant tests/helpers, build/PIT configuration or PIT investigation | Read `verification/pit.md` before selecting scope or reporting completion |
| SpotBugs | Read `verification/spotbugs.md` before selecting or running the audit |
| User-facing behavior | Follow `docs/AGENTS.md`; update `docs/en/user-guide.md`; quickstart lives in `docs/{en,zh}/user-guide.md#quickstart` |
| Demo, integrations, runtime metrics, `micrometer/`, `e2e/`, site pages or migration, planned release, performance or executor identity probes, deferred designs, historical probes or issue automation | [Specialized routes](contributing/commands.md#specialized-routes) |
| Static gates, Java conventions, verification integrity or workflow metrics | [Verification routes](contributing/commands.md#verification-routes) |

For design work check `git status --short design/` and follow documentation maintenance
before committing or retiring drafts.

## Commands

Run [route-specific commands](contributing/commands.md) from the repository root.

## Independent Review

Review [every nonempty diff](contributing/delivery.md#review), including metadata. Agent authors require a different family unless the maintainer authorizes fallback.

## Adversarial Review <a id="adversarial-review"></a>

Public APIs, documented contracts (including workflows), concurrency, security and other high-risk
changes also require [adversarial review](contributing/delivery.md#review).

## Verification And Completion <a id="verification-and-completion"></a>

Follow [delivery rules](contributing/delivery.md) through cleanup. Required gates must pass or
have a valid skip. Local scope never reduces CI coverage, review requirements or merge gates.
