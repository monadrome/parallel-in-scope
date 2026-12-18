# Delivery Rules

The root `AGENTS.md` sets Task Routes, Permissions and the Delivery path. Each contributor's
workflow sequences these gates. Before editing, read Checkout Isolation, matching Local
Verification rules, Commit And Preflight (including Code changes for code), Delivery Records and the
matching Delivery And CI steps (including Remote CI for every push or PR).
Include Contract-Derived Verification for public API, documented contract, new mechanism
or concurrency routes and Who May Update a PR for existing PRs. Recheck when scope changes.

## Checkout Isolation

For [hidden contract recovery](#hidden-contract-recovery), the assigned failing commit
is the baseline for the fresh maintenance checkout, even if unpublished. Apply the
ownership checks below relative to that baseline and stop on unexpected work or movement.
The maintenance agent commits locally only. The original agent owns integration and delivery.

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

## Exploratory Design Loading <a id="exploratory-design-loading"></a>

For large refactors, removals and dependency redesigns, generate options from the requested
end state, explicit requirements, first principles and live correctness and safety invariants.
Treat the current API and implementation as candidates.

Only after options exist, load usage examples, selling points, implementation and test
structure, adoption and migration costs, and historical rejection records. Follow scoped
`AGENTS.md` timing. Evaluate this evidence and account for affected behavior, documents,
tests and migration paths before recommending or implementing. Existing usage informs a
`0.x` decision without vetoing it. Keep unknown usage explicit.

## Local Verification

- **Documentation/site only** — check the diff, referenced paths and cited commands against
  source configuration. Run `python3 scripts/check-doc-refs.py` and applicable documentation
  gates. Skip Java tests and formatting unless another route requires them.
- **Code** — use targeted tests while iterating, run `mvn spotless:apply` for Java changes and
  finish with green `mvn test`. A full suite passing on final code satisfies targeted verification.
  Add or update tests for cancellation, context propagation, executor binding and queue changes.
- **Maven** — serialize build, test and PIT in each checkout. Independent verification
  checkouts may run in parallel.

### Mockito attach failure

If inline mocks fail because self-attach is unavailable, treat it as environmental and rerun
with the matching agent. Replace both placeholders with `mockito.version` from `pom.xml`.
Successful self-attach with a deprecation warning needs no workaround.

```bash
mvn -o test -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/<mockito.version>/mockito-core-<mockito.version>.jar
```

## Hidden contract recovery <a id="hidden-contract-recovery"></a>

Only assurance promotion, independent review and maintenance may inspect
`verification/contract-tests/` under its scoped `AGENTS.md`. Implementation agents use only
step status whenever a check could expose hidden details, even during troubleshooting.
Suppress both output streams for such checks, including repository-wide verification integrity.
Route sensitive diagnostics to scoped review. A hidden failure blocks all pushes, including drafts.

1. On the first hidden job failure, check the changelog and owning contract. If both
   document an intentional public API change in the failing range, automatically launch
   a fresh maintenance agent without asking the user. Otherwise stop for scoped review.
   A failure alone cannot establish that a test is obsolete.
2. Give that agent the base and failing commit, public contract and migration decision.
   Use an isolated checkout at the failing commit and a fresh context. The agent
   reproduces the failure and may update only hidden tests and their metadata when the
   documented change explains it. Preserve coverage of every surviving guarantee. Never
   weaken assertions, suppress tests or alter production to obtain a pass.
3. Require scoped verification and independent review. Return only commit IDs and step
   statuses to the implementation agent. If isolation is unavailable, the cause is unclear
   or unrelated, or a live guarantee fails, leave the push blocked for independent review.
4. Before integration, verify descent from the failing commit and check every incoming
   commit by path only. Reject the entire handoff if any commit is unreviewed or touches
   files outside the suite, even if later reverted. Keep test contents hidden.
5. On the combined committed tree, rerun the full hidden job in `.github/workflows/ci.yml`
   and all affected checks. Require every step to pass, including execution evidence.
   A repeat failure stops for scoped review without recursive dispatch. All other gates apply.

## Commit And Preflight

- Give each commit one purpose. Split independently acceptable or revertible changes even in
  one PR. Keep code, tests and docs for a working step together. Fixed line limits can split
  dependent edits while allowing unrelated changes. Review and verify the whole change.
- Commit only this change's files, preserving unrelated edits and staging. Use Conventional
  Commits with a lowercase summary (`feat:`, `fix:`, `refactor:`, `docs:`, `test:`).
- List every added or changed contract MUST/MUST NOT in behavior-changing commits or PR
  descriptions. No changed contract section may be silently omitted.
  Verification, workflow and governance contracts require
  explicit `MUST:` and `MUST NOT:` commit body lines.
- Deliver maintained documentation and in-flight proposals. Before landing or retiring
  proposals or committing or deleting analysis, follow [documentation maintenance](documentation.md)
  and `design/proposal-lifecycle.md` for draft authorization, harvesting and deferred questions.
- Run the [static policy checks](../verification/static-policy.md) on the committed
  range. Use the direct route check before direct agent delivery. Review the reported
  paths against all applicable routes.
- Inspect the exact committed tree after the initial commit. Documentation-only changes use
  Local Verification. Fix failures in follow-up commits and rerun affected jobs before push.
  Remote workflows still apply.

### Code changes

- After the behavior commit and before independent review, run one refactoring review using
  the contributor's engine. `refactoring-review/AGENTS.md` and `config.json` define code paths,
  detector scope and the report. Documentation-only and comment-only changes are excluded.
  Land accepted behavior-preserving refactors as separate `refactor:` commits with unchanged
  test assertions. These commits do not trigger another pass.
- On the committed tree run every locally reproducible CI/CD job regardless of task route,
  including documentation, Maven, runtime-consumer, static analysis and packaging. Follow
  [hidden-contract recovery](#hidden-contract-recovery) for the hidden job.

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

## Contract-Derived Verification <a id="contract-derived-verification"></a>

The public API, documented-contract, new mechanism and concurrency routes need verification
derived from the contract independently of the implementation: a fresh context that sees only the frozen contract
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

## Delivery And CI <a id="delivery-and-ci"></a>

### Direct development delivery

For direct changes under the [root delivery path](../AGENTS.md#current-development-line),
rebase onto the freshly fetched development tip, rerun checks whose inputs incoming commits
changed and fast-forward push. On rejection repeat from the rebase. Record instruction-only
or delivery-rule review outcomes in the delivery report. A separate PR for these changes
would add a handoff without changing checks or independent review.

### Separate branch or PR <a id="separate-branch-or-pr"></a>

- **Protected paths:** a change to any path listed under Protected infrastructure in
  [verification-integrity.md](../verification/verification-integrity.md#protected-infrastructure)
  goes through a pull request, never a direct push, so code-owner review applies. That includes
  a `REVIEWED_EXCEPTIONS` entry, which edits a protected script. This rule authorizes the separate
  branch and the pull request. Only the maintainer pushes such a change directly; an agent does not,
  and no approval it records in a commit body changes that.
- Push a separate branch for PR-required routes, a user-requested PR or named branch, or
  work already carried by an open PR. Update the PR description and verification for its
  final commits (`.github/pull_request_template.md`). Contributors without write access open
  a PR per `CONTRIBUTING.md`.

### PR rebase <a id="pr-rebase"></a>

When updating a PR branch, follow these steps before each push, PR refresh, review hand-off
and requested CI watch during delivery.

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
   rules say so. Any unpushed commit made after a conflict review, such as a fix for a failed check, returns to
   step 3, so the review covers the head that is pushed.
5. Recheck ownership on the final head. Stop and report if the check fails or either fetched
   tip has moved since step 1. Set `ref` to the PR's full branch ref (`refs/heads/<branch>`)
   and `recorded_sha` to its remote head SHA from step 1. Push only that branch with
   `git push --no-follow-tags --force-with-lease="$ref:$recorded_sha" origin "HEAD:$ref"`.
   Refresh the PR description with verification results for the new head.

Only branches that pass both [ownership checks](#pr-ownership) qualify for this force push.

### Unattended issue runner

In `scripts/issue-agent.py` sessions commit locally only. The runner pushes `auto/issue-*`,
opens a PR into the current development line and merges only after its own gates.
Read `design/issue-automation.md`. This overrides direct push.

### Remote CI

For direct pushes and PRs, the required local preflight, reviews and delivery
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
