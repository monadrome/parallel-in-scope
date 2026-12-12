# AGENTS.md

## Project

**parallel-in-scope** is a Java structured-concurrency toolkit built on Guava `ListenableFuture`
and Alibaba `TransmittableThreadLocal`. Build and dependency versions live in `pom.xml`;
executable verification commands live in `.github/workflows/`.
The standalone `blocking-queues` implementation and tests belong to its separate repository.

## Current Development Line

- All new work targets `dev/v0.6.0`, including agent pull requests; never develop on `main`.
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
- Delivery path: the first matching rule decides how a change reaches the development line.
  1. Protected paths, issue-runner sessions, and contributors without write access keep their PR
     rules (Delivery And CI in [delivery rules](contributing/delivery.md)).
     A change that Permissions routes through a PR takes one too, and so does any change that
     introduces or changes a direct low-level concurrency primitive (Design Decisions).
  2. A change that edits executable code or test logic under `core/` goes through a pull request,
     together with the documentation paired with it. An edit that touches only Javadoc or comments
     is not such a change.
  3. Every other change is committed and pushed directly to the development line with no PR,
     unless the user asks for a PR or names a branch, or an open PR already carries it:
     documentation, including Javadoc- or comment-only edits under `core/`, and also
     instructions, unprotected scripts, `demo/`, `integrations/`, and build files.
     In particular, commit changes confined to **agent instructions and delivery rules**
     directly without opening a new PR, even when they change a governance contract.
     Rules 1 and 2 still cover protected files, GitHub Actions and executable core changes,
     including the executor wait graph.
- Documentation sync is standing authorization: when documentation is stale or out of sync with
  the code or with other documents, update it without waiting for a change request, including
  existing Chinese content.

## Context Loading

Select the task route below, then load matching subject documents and scoped `AGENTS.md` files.
Follow each pointer when its stated condition applies; leave other references unloaded.
A request for analysis authorizes analysis, not applying its proposals; documentation sync is
the one standing exception (Current Development Line).

For **every modification**, including one delivered with `ff`, read the
[delivery rules](contributing/delivery.md) before editing: checkout isolation, local
verification, small commits, preflight, and delivery.
Read-only questions use the subject routes only.
This repository tracks no agent workflow: skills, review tooling, and delivery procedures come
from each contributor's untracked local instructions, and every workflow must satisfy the gates
named here and in the documents these routes load.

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
Implementation and production-fixing agents keep `verification/contract-tests/` unread by default.
Its scoped instructions define the assurance-promotion, independent-review, and maintenance routes
that may load it.
Committed-tree preflight may run the hidden-contract CI job and `scripts/check-contract-tests.py`
without loading the suite. Use only each step's pass/fail status. On failure, do not read its
failure output, reports, or sources, and do not change code to satisfy it; stop before pushing
and report the failing step for the routes in `verification/contract-tests/AGENTS.md`.

## Task Routes

Classify by the smallest change satisfying the request. Routes are cumulative; the more
restrictive gate wins. If the task crosses into a gated route, stop and reclassify.

| Request shape | Route | Do not |
|---|---|---|
| User says `ff` | Deliver the change directly to the development line with no PR, instead of the PR that Delivery path rule 2 requires for executable code or test logic under `core/`. Every other route, check, and review applies unchanged | Use `ff` on your own initiative; treat `ff` as waiving review, contract-derived verification, PIT, or any gate; use it to skip a PR that rule 1 or another route requires |
| Mechanical, non-behavioral one-file edit | Edit, narrow check, commit, lightweight independent review | Write a proposal or run full adversarial review |
| Reproducible behavior defect | Reproduce first, fix the root cause, regression test, reverse verification | Fix by inspection or finish without a failing case |
| Public API, documented contract, or new mechanism | Read `design/first-principles.md` and the owning contract. Record the design and rejected alternatives in the contract (a proposal only for a multi-PR redesign). Use a PR except for the instruction-only case below. List decisions under `Needs maintainer` and follow [contract-derived verification](contributing/delivery.md#contract-derived-verification) | Omit design decisions from the PR or direct commit |
| Cancellation, interruption, deadline, visibility, context propagation, executor binding, or queue behavior | State invariants/interleavings; test every race using shared fixtures; run registered race-claim checks, full suite, and adversarial review; contract-derived verification per the [delivery rules](contributing/delivery.md#contract-derived-verification) | Treat compilation or one green run as proof |
| Documentation/site only | Check diff, referenced paths and commands; run `python3 scripts/check-doc-refs.py`; lightweight independent review | Run Java tests or formatting unless another route applies |
| Dependency/build | Patch/minor: dependency audit (`python3 scripts/check-dependency-updates.py`), `mvn test`, local runtime-consumer matrix. New dependency or major upgrade: the same checks on a PR, flagged under `Needs maintainer` | Push a new dependency or major upgrade directly to the development line |
| Release, snapshot, merge into `main`, or issue-runner delivery | Maintainer action, or `design/issue-automation.md` for the runner | Initiate, push, or merge outside that route |

Workflow and governance contracts follow the documented-contract route. When only agent
instructions or delivery rules change, use Delivery path rule 3, record decisions in the
commit body and list `Needs maintainer` items in the delivery report. All checks and reviews
still apply. Maintainer direction in the session or a `Needs maintainer` entry in the PR or
direct delivery report replaces a proposal. Commits require `MUST:` and `MUST NOT:` body lines.
When public API/contract direction is settled in session and lands immediately, update the
owning contract directly rather than create a transient proposal; record rejected alternatives
under the documentation-maintenance decision-rationale rules.

## Commands

Run from the repository root. Select checks by route, not by copying the whole catalog.

```bash
mvn test -Dtest='ClassName#methodName' # targeted test
mvn test                            # full library suite
mvn spotless:apply                  # Java changes only
python3 scripts/check-doc-refs.py
python3 scripts/check-local-links.py
python3 scripts/check-project-baseline.py
```

The [command reference](contributing/commands.md) owns specialized checks, static analysis,
metrics, and optional remote CI checks.

## Design Decisions

Optimize correctness, API coherence, maintainability, and user experience across the affected
path, not just diff size or local complexity. Trace callers/shared mechanisms within the reading
scope; count complexity moved to other components or users. Explain material tradeoffs and
report unrelated improvements separately. Optimize for structured concurrency and user safety
and convenience; prefer parameterizing existing mechanisms.
For new capabilities/APIs/mechanisms, apply `design/first-principles.md` before implementation.

Before introducing or changing direct low-level concurrency primitives (`Thread.interrupt()`,
`synchronized`), record in the PR's Decisions section why higher-level alternatives are
insufficient, the mechanism, and its risks, and list it under `Needs maintainer`; the maintainer
confirms it at PR review. The ordered ladder is in `refactoring-review/lenses/concurrency.md`.

## Key Conventions

For implementation or review of code or prose, read
[code/prose conventions](contributing/conventions.md): it owns
Javadoc/comment layers, spelling, Java naming, nullability, immutability and declared types,
checks, logging, and public API evolution. For documentation language, including existing Chinese
content, read Documentation Audiences in
[documentation maintenance](contributing/documentation.md)
before editing that content.

## Independent Review

Every non-empty change gets an independent review before delivery: a reviewer other than the
author covers the complete diff, including metadata. An agent-authored change is reviewed on a
different model family than its author. A failed, timed-out, or unreadable review is blocked,
not clean; confirmed findings are fixed in follow-up commits and re-reviewed. A code change gets
the refactoring review in the [delivery rules](contributing/delivery.md) first. The project
does not prescribe review tooling.

## Adversarial Review

Public API, documented-contract, concurrency/security-sensitive, workflow-contract, and other
high-risk changes also get an adversarial review after the initial commit: a reviewer tries to
break the stated invariants, interleavings, and contract claims rather than read for style.
For executable production, mutation-relevant test/helper, build/PIT configuration changes, or
investigation of a PIT result, read `verification/pit.md` before selecting scope or reporting
completion.

## Verification And Completion

Complete the applicable local checks, reviews and delivery steps. Each required gate must pass,
have a valid skip, or remain blocked by an external cause after a retry. Report blocked gates
with their causes, fix failures caused by the change and name each decision made on the
maintainer's behalf.

Skip delivery metrics, `ledger/` records and review archives on `llm-ledger` unless the
user explicitly requests them for a specific workflow evaluation. This overrides local
workflow defaults, including worktree cleanup. Summarize significant decisions and findings
in commit messages and any PR description. All review and verification gates still apply.

For direct pushes and PRs, finish without waiting for remote CI, even if a local workflow
normally waits. If still working about 20 minutes after a push, prefer one status check.
Watch CI to completion only on request. See the [delivery rules](contributing/delivery.md)
for verification, commits, preflight, delivery and remote CI.
Conventional Commits and the `MUST:`/`MUST NOT:` body lines for contract changes are in
Commit And Preflight there.

## Issue Tracking

For issue/PR maintenance or a public API/contract proposal, read Issue Tracking in
[operations](contributing/operations.md); external contributors
also follow `CONTRIBUTING.md`. The optional issue runner follows `design/issue-automation.md`.

## Permissions

Authorized: local tests, Java formatting, repository checks using the existing toolchain and
installed dependencies; PIT under its verification contract; deleting tracked files retired
or replaced by this change, recording where their behavior/conclusions live. Patch/minor
upgrades of dependencies/plugins in the three audited POMs require the dependency audit plus
passing library tests and the local runtime-consumer CI job.

Also authorized: launching the separate agents a route requires (independent and adversarial
reviewers, refactoring-review detectors, isolated test generation); workspace rules take
precedence over a global rule against unrequested subagents.

Through a PR that lists the change under `Needs maintainer`, without asking first: adding
dependencies/plugins, major upgrades, changing the build JDK or Java 8 baseline, and editing
`.github/workflows/` or `mkdocs/requirements.txt`.

Left to the maintainer: deleting others' untracked or out-of-scope files, full release builds,
`mvn deploy`, merging any pull request, releases, merging into `main`, and messages outside the
session. Never commit secrets, `.env`, keys, or credentials.

## Document Routes

Load only the matching row, then follow that document's subject-specific routes.

| Subject | Read when relevant |
|---|---|
| Execution engine, cancellation, groups, context, extensions, proposals | `design/AGENTS.md`: match summaries; current contracts govern behavior; proposals/analysis do not |
| Core architecture, token binding, prepared task views, interruption | `core/AGENTS.md` |
| Documentation or instruction changes | [documentation maintenance](contributing/documentation.md): audiences, references, design lifecycle, decision rationale |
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
| Hidden contract regression promotion or maintenance | `verification/contract-tests/AGENTS.md`; other implementation routes keep the suite unread |
| Java convention gate | `verification/java-conventions.md` when changing the gate or diagnosing a finding |
| Verification integrity gate | `verification/verification-integrity.md` when changing tests or verification infrastructure, or diagnosing a finding |

For design work, check `git status --short design/` for uncommitted analysis and follow the
analysis/proposal lifecycle in documentation maintenance before committing or retiring drafts.
