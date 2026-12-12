# Delivery Rules

Project rules for verifying, committing, and delivering a change, for every contributor and
every agent workflow. The root `AGENTS.md` owns task routes, the Delivery path, and
permissions; a contributor's workflow decides how it sequences these steps.

## Checkout Isolation

Before the first edit and each commit, check for unfamiliar modified or untracked files, other
agents' commits ahead of the fetched tip, and unexpected branch or HEAD movement. When that
ownership check finds another agent's work or unexpected HEAD movement, create an
owned worktree from the freshly fetched upstream declared in `.agents/project-baseline.json`:

```bash
git worktree add -b <topic> .worktrees/<topic> <upstream-ref>
```

Carry over only your own changes as a patch of your paths, then return those paths in the
shared checkout to their committed state. Verify, commit, and deliver from the owned worktree.
Leave others' files and commits intact: do not commit, stash, reset, rebase, or switch branches
in the shared checkout, and never push their commits. After delivery, remove the worktree and
delete its branch once the pushed tip contains the change.

## Local Verification

- **Code:** use targeted tests while iterating, run `mvn spotless:apply`, and finish with green
  `mvn test`. A full suite passing on the final code also satisfies targeted verification;
  avoid rerunning solely for a second workflow step. Cancellation, context propagation,
  executor binding, and queue changes require added or updated tests.
- **Documentation only:** check the diff, referenced paths, and cited commands against source
  configuration; run the applicable documentation gates. Java tests/formatting apply only
  if executable code or build behavior also changes.
- **Maven execution:** run build/test/PIT serially within one checkout. Independent verification
  checkouts may run in parallel.
- **Mockito attach failure:** if inline-mock tests fail because self-attach is unavailable,
  treat it as environmental and rerun with the jar matching `mockito.version` in `pom.xml`:

  ```bash
  mvn -o test -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/<mockito.version>/mockito-core-<mockito.version>.jar
  ```

  Replace both placeholders with the POM value. Successful self-attach with only a deprecation
  warning needs no workaround.

## Commit And Preflight

- **Keep commits small.** Give each commit one purpose. Before committing, split out any
  change a reviewer could accept or revert independently, even within one PR. Keep the code,
  tests, and documentation needed for a working step together. A fixed line limit can split
  dependent edits and still allow unrelated changes. Review and verify the full change.
- Commit only this change's files, leaving unrelated modifications/staging intact. Use
  Conventional Commits with a lowercase summary (`feat:`, `fix:`, `refactor:`, `docs:`, `test:`).
- Behavior-changing commits or PR descriptions list every contract MUST/MUST NOT added or
  changed. Verification/workflow contract commits use explicit `MUST:` and `MUST NOT:` body
  lines. No changed contract section may be silently omitted.
- **Refactoring review:** a code change gets one refactoring-review pass after its behavior
  commit and before independent review, against the rules in `refactoring-review/`; its
  `AGENTS.md` and `config.json` define which paths count as code, detector scope, and the run
  report. Documentation-only and
  comment-only diffs do not count. Accepted behavior-preserving refactors land as separate
  `refactor:` commits with unchanged test assertions; those commits do not trigger another pass.
  The engine that runs the pass comes from the contributor's workflow.
- **Committed-tree preflight:** after the initial commit, inspect the exact committed tree.
  For code changes, run every CI/CD job reproducible
  locally, regardless of the selected task route: documentation, Maven, runtime-consumer,
  static-analysis, and packaging jobs. The hidden-contract job follows the root Context Loading
  exception for `verification/contract-tests/`. Documentation-only changes follow Local Verification
  instead of running Java jobs. Fix a failure in a follow-up commit and rerun the affected
  job before pushing. Remote checks still run under the repository's workflows.
- **Documentation lifecycle:** delivery includes maintained documentation and in-flight
  proposals. Before landing/retiring proposals or committing/deleting analysis, read
  [documentation maintenance](documentation.md) and `design/proposal-lifecycle.md`.
  Analysis drafts are temporary inputs; commit them only when explicitly requested, under
  `design/analysis/`. Harvest conclusions before deleting them. Preserve deferred questions and their
  reconsideration triggers in the decision log before retiring their full text.

## Delivery Records <a id="delivery-records"></a>

Record significant decisions and review findings in the relevant commit messages and any
PR description. Explain what changed in response, how it was verified and what remains
unresolved. For findings after the last commit, use the delivery report and update the PR
description if one exists.

For routine work, including code changes and issue-runner sessions, skip process metrics
and review archives. Do not tally usage or interventions, run `scripts/process-metrics.py record`,
write or commit records under `ledger/`, or push review runs to `llm-ledger`. This applies
through worktree cleanup even if a local workflow requires those steps. Keep all required
reviews, dispositions, regression tests and verification evidence, including PIT archives.

Collect detailed metrics or preserve review runs only for an explicitly requested, scoped
[workflow evaluation](../verification/delivery-ledger.md). Commit or publish the results
only if the request includes that step. Routine archives add commits and cleanup work while
incomplete usage data makes cost comparisons unreliable. Keep the existing records available
for historical analysis.

## Contract-Derived Verification

The public API/documented-contract and concurrency routes need verification derived from the
contract independently of the implementation: a fresh context that sees only the frozen contract
and the public API writes candidate tests, and they run against the real implementation. How the
run is carried out belongs to the contributor's workflow; eligible regressions are promoted into
`verification/contract-tests/` under its `AGENTS.md`.

Classify the semantic effect of the complete diff, not its number of files, lines, or methods.

**Run required** when any condition holds:

- observable behavior or requirements change, including preconditions, outcomes, exceptions,
  ordering, lifecycle, resource ownership, cancellation, deadline, context, executor, queue,
  visibility, or interleaving semantics;
- implementation changes affect those behaviors or a shared mechanism behind them, including
  behavior-preserving refactors of concurrency-sensitive code;
- test or oracle changes weaken, remove, or replace evidence for those behaviors;
- the implementing or reviewing model identifies an unresolved contract gap, inadequate
  behavioral evidence, possible silent false success, or another reason independent
  contract-derived verification would add signal.

**Skip eligible** only when none of them holds. Examples include a mechanical public method
signature change with unchanged behavioral and concurrency semantics,
documentation edits that leave library requirements unchanged, or agent-workflow edits that
change neither library runtime contracts nor their behavioral evidence. A signature change that
alters overload resolution, nullability, callback semantics, or any other observable contract is
not mechanical.

Record `assurance: SKIPPED`, the changed scope, and the semantic reason no required condition
holds in the initial commit message, or in the PR description when an existing PR carries the
work. The independent reviewer confirms the skip against the complete diff. Record that confirmation
in a review comment on the PR or, for direct delivery, in the delivery report. If the author or the
reviewer cannot establish that no required condition holds, or a reviewer questions or rejects the skip, upgrade the change to **Run
required**; an unreviewed or unrecorded skip does not satisfy the gate.

A required run has no waiver. It runs after the initial commit, so its frozen scope is committed.
A run that an external blocker keeps from finishing after a retry is reported blocked with its
exact cause and listed for the maintainer, and keeps its blocked status; a run that fails on the
change is fixed, never handed off. A run passes only on its own
final pass verdict; a failed, blocked, inconclusive, or missing result does not pass. An earlier
run remains valid after later commits only when its frozen scope still covers the semantic diff
and every later change is independently confirmed skip-eligible; otherwise rerun it, and never
rewrite its frozen inputs to make an old result cover a new head.

Running this verification for every mechanical API or documentation edit was rejected because
its cost buys no new behavioral evidence. Letting diff size or the implementer alone waive the
run was rejected because small semantic changes can be high-risk and correlated implementation
and test assumptions are the blind spot this gate addresses.

## Who May Update a PR <a id="pr-ownership"></a>

For an existing PR, agents check the assignment before preparing changes and again before
each push, PR refresh, review hand-off or requested CI watch. Runner branches (`auto/issue-*`) follow
[issue automation](../design/issue-automation.md#execution-and-gates).

1. **Assignment.** This session must have opened the PR or received an explicit user request
   for this task on this specific PR. A mention, a plan to merge or a shared Git identity
   is insufficient. Stay within the assigned task.
2. **Branch changes.** Before editing the branch or rebasing its commits in any worktree,
   verify that the PR's head repository, the fetch URL (`git remote get-url origin`) and the
   sole push URL (`git remote get-url --push --all origin`) all identify this repository.
   Fetch the development line and PR branch from `origin`. Record both tips. Every commit in
   `<development tip>..<recorded remote head SHA>` and `<development tip>..HEAD` on the PR
   branch must have this checkout's `user.email` as its author email.

If a required check fails or is inconclusive, stop, report why and leave the PR and branch untouched.

## Delivery And CI

- **Direct development delivery** (changes the root `AGENTS.md` Delivery path sends directly, and a
  change that only Delivery path rule 2 sends through a PR when the user says `ff`):
  rebase onto the freshly fetched development tip, rerun
  checks whose inputs incoming commits changed, and fast-forward push. On rejection, repeat
  from the rebase. Root approvals still govern releases, deployment, and `main` integration.
  For changes confined to agent instructions or delivery rules, record decisions in the
  commit and review outcomes in the delivery report. A separate PR would add a handoff
  without changing the required checks or independent review. Classify mixed changes by
  the full diff under the [root delivery path](../AGENTS.md#current-development-line).
- **Protected paths:** a change to any path listed under Protected infrastructure in
  [verification-integrity.md](../verification/verification-integrity.md#protected-infrastructure)
  goes through a pull request, never a direct push, so code-owner review applies. That includes
  a `REVIEWED_EXCEPTIONS` entry, which edits a protected script. This rule authorizes the separate
  branch and the pull request. Only the maintainer pushes such a change directly; an agent does not,
  and no approval it records in a commit body changes that.
- **Core-code PR, named branch, or existing PR:** push a separate branch when the root
  `AGENTS.md` Delivery path requires a PR (`ff` replaces only rule 2's PR), another route
  requires one, the user names a branch, or an open PR already carries the work. Update the PR
  description and verification for its final commits (`.github/pull_request_template.md`).
  Contributors without write access open a PR per `CONTRIBUTING.md`.
- **PR rebase** <a id="pr-rebase"></a> applies only when the task includes updating the PR
  branch. Before each push, PR refresh, review hand-off, and requested CI watch during delivery,
  follow these steps.
  1. Run both [ownership checks](#pr-ownership). Integrate any remote commit missing locally,
     then confirm the recorded SHA is an ancestor of the local head. Stop and report without
     pushing if integration or the ancestor test fails.
  2. If the recorded development tip is not an ancestor of the local head, record the old base
     and head, then rebase onto that tip. Resolve conflicts only in the PR's own commits.
     Stop and report if that requires deciding another change's behavior.
  3. When the rebase needed conflict resolution, treat the rebased range as a new change for
     review before pushing. The tier is the stricter of the branch's task route and the routes
     of the resolved paths (routes are cumulative). Review `<new base>..<new head>` at the depth that tier requires
     together with the incoming `<old base>..<new base>` changes in the resolved paths. Add
     `git range-diff <old base>..<old head> <new base>..<new head>` to show what the resolution
     changed, and rerun the checks of every applicable route.
  4. Rerun the checks whose inputs the incoming commits changed. Head-bound results such as PIT
     and contract-derived assurance runs are not fresh after a rebase unless their own freshness
     rules say so. Any
     unpushed commit made after a conflict review, such as a fix for a failed check, returns to
     step 3, so the review covers the head that is pushed.
  5. Recheck ownership on the final head. Stop and report if the check fails or either fetched
     tip has moved since step 1. Set `ref` to the PR's full branch ref (`refs/heads/<branch>`)
     and `recorded_sha` to its remote head SHA from step 1. Push only that branch with
     `git push --no-follow-tags --force-with-lease="$ref:$recorded_sha" origin "HEAD:$ref"`.
     Refresh the PR description with verification results for the new head.

  Only branches that pass both [ownership checks](#pr-ownership) qualify for this force push.
- **Unattended issue runner:** in `scripts/issue-agent.py` sessions, commit locally only. The
  runner pushes `auto/issue-*`, opens a PR into the current development line, and merges only
  after its own gates. Read `design/issue-automation.md`; this branch overrides direct push.
  Agent PRs never target `main`.
- **Remote CI:** for direct pushes and PRs, the required local preflight, reviews and delivery
  steps are sufficient. Waiting for every remote run adds time and cost after local verification.
  Pending or unobserved remote checks alone do not hold a PR in draft or delay the final
  report. Existing merge and release gates still apply.
  - If you are still working when roughly 20 minutes or more have elapsed since your push,
    prefer one status check for that exact commit. Use an available result from the PR if it
    covers that commit. Do not wait, set a timer or poll to reach this point.
  - Report local results separately from any remote status observed. Report known failures
    and fix those caused by the change. Never watch, retry or fix a different delivery's checks.
  - Only when the user requests a watch, run `python3 scripts/watch-delivery-ci.py <sha>`
    through completion for the pushed commit. After a fix, watch the new tip. Retry an
    external failure once and report any remaining blocker with its cause.
