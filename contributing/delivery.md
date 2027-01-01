# Delivery Rules

The [root instructions](../AGENTS.md) set permissions and task routes. Select the [delivery path](#delivery-path) before editing.
Before edits, read [Checkout Isolation](#checkout-isolation), [Local Verification](#local-verification),
[Commit And Preflight](#commit-and-preflight), [Review](#review), [Delivery Records](#delivery-records)
and the applicable [Delivery And CI](#delivery-and-ci) steps. For an existing PR, first
check [ownership](#pr-ownership).

## Delivery path <a id="delivery-path"></a>

The first match governs the whole change.

1. Require a PR for [protected paths](#separate-branch-or-pr),
   issue runners (local commits only), contributors without write access, introducing or
   changing direct low-level concurrency primitives and any other mandatory PR route.
   Public APIs, documented contracts and new mechanisms require a PR unless confined
   to agent instructions or delivery rules.
2. Executable code or test logic under `core/` (including the executor dependency graph) requires
   a PR with paired docs. Explicit user `ff` waives only this PR rule, never checks or review.
3. Otherwise commit and push directly unless the user requests a PR, names a branch or
   an open PR carries the work. This covers core comments/Javadoc and changes confined
   to agent instructions or delivery rules, including governance contracts.

## Checkout Isolation <a id="checkout-isolation"></a>

Run `git fetch origin` at the start of a change and before each commit and push,
even for consecutive commits. Check ownership before
changing branches or integrating upstream. If behind, use `git merge --ff-only` without local
commits or `git rebase --autostash` onto upstream with local commits. Preserve both sides.
Stop and report conflicts unless [PR rebase](#pr-rebase) permits resolution. Before a
development-line push, release, snapshot or development-line maintenance, read Current
Development Line in [operations](operations.md).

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

## Local Verification <a id="local-verification"></a>

Trace callers, shared mechanisms and test evidence for the planned change. Apply all matching
rows and use the strongest scope. Recheck that choice against the whole committed range. Use full verification
for high-risk executable changes (including destructive tooling), unclassified code or
uncertain impact. File count and private visibility alone cannot justify narrower checks
because a small diff can change a shared protocol.

| Change | Local scope | Evidence |
|---|---|---|
| Documentation, site, comments or non-executable formatting | Documentation | Check the diff, references and cited commands against their sources. Run `python3 scripts/check-doc-refs.py` and applicable documentation checks. Build the site for site changes. Walk through affected routes for governance edits. |
| Isolated tooling, standalone module, advisory job setup or additive test | Focused | Run affected tests and exercise the changed command or job with its real prerequisites. Include affected consumers. |
| Behavior-preserving internal code with bounded callers | Focused | Run tests covering the changed paths, callers and boundary cases. Explain why results, errors, ordering and shared state are unchanged. |
| Library behavior, public API, runtime contract, shared mechanism, concurrency, security, project build configuration or dependency declaration change | Full | Run the complete local suite below. Project build and dependency changes also require `python3 scripts/check-dependency-updates.py`. |
| Weakened or replaced test evidence, changes to executable verification gates, or a required contract-derived run | Full | Exercise affected gates, including their failure paths when enforcement changes. |

When only the documentation row applies, skip Java tests and formatting. Governance and workflow
contracts still require [adversarial review](#review) and an assurance decision, even in Markdown.

**Focused verification** requires independent confirmation that the selected checks cover
the impact and that [CI](../.github/workflows/ci.yml) will run the remaining jobs before
merge. Use full verification if coverage is insufficient, the reviewer disagrees or the
code will bypass PR checks, including direct core delivery with `ff`.

- When a private aggregation helper reads the same counters in the same order, test
  the totals, individual outcomes and boundary cases. A change to visibility or sampling
  order requires full verification.
- Installing an existing adapter for an advisory job leaves project build inputs unchanged.
  For the orphan report, start without project snapshots and run both report modes.
  Changing a dependency declaration or a required CI gate takes the full route.

**Full verification** runs every locally reproducible CI/CD job on the committed tree.
Include the full Maven suite (`mvn test` or the equivalent CI build), hidden regression job,
registered race checks, documentation, static analysis, packaging and runtime-consumer matrix.
For the hidden job follow [hidden recovery](#hidden-contract-recovery).

### Gates at every scope <a id="scope-gates"></a>

- For a reproducible defect, reproduce it first, fix the cause and add a regression.
  Temporarily revert only the fix, verify the regression fails, restore the fix and verify it passes.
  Only [eligible tooling findings](#finding-severity) may defer the fix and regression
  to follow-up after reproduction.
- For concurrency changes, state invariants and interleavings and test each affected race
  with shared fixtures. Add or update tests for cancellation, context propagation, executor
  binding and queue changes.
- Match changed code, tests and shared fixtures against the [race registry](../verification/race-claims/claims.json).
  Include claims whose statement or evidence changed only in documentation. A class selector
  covers the whole test class. For affected claims, run `python3 scripts/check-race-claims.py`
  on the committed tree. Repeat `--id <claim>` for a known subset or run the full registry
  if unsure. Check each selected ID, source head and registry hash in
  `target/race-claims/results.json`.
  For mutations, inspect the failure in the cited test before claiming
  [proof](../verification/race-claims/README.md). The summary can include stale rows.
  Static preflight and ordinary test runs do not run this harness.
- For public API, documented contracts (including governance), new mechanisms and concurrency,
  decide [contract-derived verification](#contract-derived-verification) before the initial commit.
- For Java code changes, format sources with `mvn spotless:apply` in the affected module and check formatting.
- Apply [PIT scope](../verification/pit.md) independently. A focused core refactor still needs
  scoped mutation evidence. Serialize Maven and PIT in each checkout.
- Run [committed preflight](#commit-and-preflight) and [review](#review) for every diff.
  Record the selected scope, supporting evidence and jobs left to CI with reasons in the delivery report.

Run a check once when the same result covers several routes on identical inputs. A passing
suite covers its included tests. Rerun affected checks when inputs change and respect each
gate's freshness rules. Remote workflows and mandatory checks before merge stay unchanged.

### Diagnostic progress <a id="diagnostic-progress"></a>

For changes to a core diagnostic or its ordering, identify the last required
cancellation, publication or release on each affected path. Include indirect
reporting by libraries and inline callbacks. Trace argument evaluation,
formatting, handoff and handler execution. A stall in a background handler
leaves earlier work on the caller untested.

For each affected stage that can block, show which obligations finish before
it starts. For any still outstanding, stall that stage and confirm entry.
Check each required outcome from an independent thread while the stall holds.
Bound waits, fail on premature release and unblock the stage in `finally`.
A throwing handler tests exception isolation. A blocked handler tests progress.

For example, when a child reports an error during parent cancellation,
verify that the remaining sibling and pending submission receive cancellation.
The parent token can already say `CANCELLED` while both remain pending.
For publication or release, observe the result or resource itself.

For an asynchronous handoff, also exercise saturation and shutdown where
applicable. Check the caller's progress and the documented delivery policy
separately. A fallback that runs the handler on the caller can restore the
same dependency.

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
Route sensitive diagnostics to scoped review. Stop all pushes, including drafts, subject
only to the [environment exception](#blocked-delivery).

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
   or unrelated to the documented change, or a live guarantee fails, stop for scoped review.
4. Before integration, verify descent from the failing commit and check every incoming
   commit by path only. Reject the entire handoff if any commit is unreviewed or touches
   files outside the suite, even if later reverted. Keep test contents hidden.
5. On the combined committed tree, rerun the full hidden job in `.github/workflows/ci.yml`
   and all affected checks. Require every step to pass, including execution evidence.
   A repeat failure stops for scoped review without recursive dispatch. All other gates apply.

**Public contract summary.** Keep the automatic maintenance handoff in step 3 limited
to commit IDs and statuses. If separate scoped review confirms a live public guarantee
fails, a hidden-suite maintainer may write a fresh summary for the implementer. Include
only the contract ID (`C-<id>`), public preconditions and publicly observable expected
and actual behavior. Omit test names, code, fixtures, assertion text, traces and logs.
If that boundary cannot be maintained, return only status and keep the issue with scoped
review. The summary cannot clear a blocked push. Reproduce the violation independently
through the public API before changing production code.

## Commit And Preflight <a id="commit-and-preflight"></a>

- Give each commit one purpose. Split independently acceptable or revertible changes even in
  one PR. Keep code, tests and docs for a working step together. Fixed line limits can split
  dependent edits while allowing unrelated changes. Review and verify the whole change.
- Deliver independent tooling and unrelated contract clarifications separately so a blocked
  check on one does not hold up the other.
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
- Verify the committed tree at the [selected scope](#local-verification). Fix introduced
  failures in follow-up commits and rerun affected checks before pushing.

## Review <a id="review"></a>

After the initial commit, review the complete committed range. This timing applies to
independent and adversarial review, including governance and documentation changes.

For code, run one refactoring review before independent review.
`refactoring-review/AGENTS.md` and `config.json` define applicability,
detector scope and reporting. Land accepted refactors separately as `refactor:` commits with
unchanged test assertions. These commits do not trigger another refactoring pass.

Independent review checks every changed path and the chosen verification scope. Documentation
and mechanical non-behavioral one-file changes qualify for lightweight review unless a stricter
route applies. When [adversarial review](../AGENTS.md#adversarial-review) applies, also
challenge the invariants, interleavings and contract claims against the implementation.

If a different reviewer family is unavailable, use an authorized fallback within its approved
scope without asking again. Each fallback reviewer needs a fresh read-only session and a
model distinct from the author's and every other reviewer's.
Keep completed eligible reviews and fill only the missing seats. Count each
verified model once across aliases and retries. Record the fallback reason,
actual models, shared families and commit range each reviewed. A second
invocation of one model cannot supply an independent opinion.
Preserve reviewer count, strength and coverage. Block failed, timed-out,
unverified or unreadable reviews.
Assess every finding before planning another fix and again before delivery.
At any round, [report all unresolved findings](#blocked-delivery) and block
delivery unless each one qualifies for the tooling exception below. Fix
blockers in follow-up commits and re-review.

### Which findings may wait? <a id="finding-severity"></a>

**Always block** defects and unresolved risks affecting core correctness,
data safety or verification integrity. This includes a possible false pass,
lost or weakened required evidence, unsafe writes, disclosure, and violations
of library or authorization contracts.
Rarity, a low severity label or exhausted rounds cannot lower these requirements.

A confirmed issue may remain open at delivery only if **all** conditions hold.

1. It affects only contributor tooling. The impact is low, the trigger is rare
   and the outcome is recoverable. Explain the evidence for each judgment.
   Include reproduction evidence for reproducible defects as required by the
   [scope gates](#scope-gates).
2. The failure is visible and a verified safe recovery or workaround exists.
   Required checks, review coverage and the requested outcome remain intact.
   For example, an optional status display that stops with a clear error may
   qualify if the same result can be checked independently. Reporting a failed
   check as successful always blocks.
3. Record a durable follow-up before delivery in the retained delivery report
   or review ledger. Identify the revision, affected tool, trigger, impact,
   evidence, recovery and next action. Include it in the delivery report and
   any authorized PR description. Give the maintainer the complete public
   record or a stable reference they can use after checkout cleanup. Follow
   [issue tracking](operations.md#issue-tracking). Keep restricted details
   isolated. This rule grants no authority to open an issue or post a comment.

Mark these items **deferred** and keep their history. Reassess them on the final
revision and when new evidence arrives. Update the durable record with the
revision, evidence and verified recovery from that reassessment before delivery.
If a condition fails or remains uncertain, block delivery. A deferral cannot
waive a gate, turn a failure into a pass, reset the retry budget or override
a stricter instruction. This keeps routine delivery from waiting on rare
presentation errors without relying on severity labels alone.

## Delivery Records <a id="delivery-records"></a>

Lead the PR and final report with the outcome, user impact and remaining risk.
Keep decisions, required checks, exceptions and unresolved items traceable.
For a long PR, put the commit map, detailed contracts and batch evidence in
labelled disclosure sections. Keep actionable blockers visible.
Always disclose non-passes, fallbacks and decisions made for the maintainer
outside collapsed sections. Summarize passing checks once in the final report
and link to the full record for routine detail.

Retry external failures once and report any remaining blocker with its cause.
A retry requiring fresh generation follows the [launch budget](#contract-derived-verification).
If no slot remains, record the pending retry and block delivery until the maintainer
authorizes the next launch and the retry runs. A pending retry cannot satisfy
the [environment exception](#blocked-delivery). Authorization adds no extra retry.
Include decisions made for maintainers in the delivery report.

Record significant decisions and review findings in the relevant commit messages and any
PR description. Explain what changed in response, how it was verified and what remains
unresolved. For findings after the last commit, use the delivery report and update the PR
description if one exists and the update is authorized.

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

### Blocked delivery <a id="blocked-delivery"></a>

At the round limit, stop further attempts. Report every unresolved finding with
the affected revision, remaining risk, evidence and next action. List [eligible
tooling follow-ups](#finding-severity) separately. Treat all other unresolved
findings, including uncertain risks, as blockers. Keep the change out of direct
delivery, PR readiness and merge until blockers are resolved and required gates
pass or have a valid skip. Where the delivery path permits a draft,
report unresolved gates there. Respect all stops on pushing.

**Verification failures** block all pushes, including drafts. This covers
[hidden checks](#hidden-contract-recovery) and contract-derived verification through
test promotion. A regression, failed assertion or unknown cause always blocks the push.

**Environment exception.** After one retry, an independent reviewer authorized for the
step must confirm that an external environment problem alone prevented verification on
the reviewed commit. A timeout, a generic environment label or another passing suite
cannot establish that. For hidden checks, keep diagnostics isolated and communicate
only the draft decision for that commit and step separately from the check result.

With that confirmation, push a separate branch solely to open or update a draft PR
if the delivery path already permits it and all other gates pass or have valid skips.
Record the reviewer, commit, blocked step and required rerun under `Needs maintainer`.
The check stays blocked. Require it to pass on the final revision before direct delivery,
PR readiness or merge.

## Contract-Derived Verification <a id="contract-derived-verification"></a>

For the [applicable routes](#scope-gates), classify the complete diff by its semantic
effect. File, line and method counts cannot determine the classification.

### Plan the run before generating tests

Record the base, committed input, requirements, generation count and intended
output in the delivery evidence. Decide the threshold below on the complete
change. Give the independent reviewers the same boundary before generation.
Keep a single count across worktrees, handoffs, promotions and interrupted sessions.

Allow **two automatic generation cycles per delivery**. This gives a new
finding one follow-up without letting a run repeatedly trigger itself.
Before each fresh launch, including a replacement after failure, reserve
one cycle exclusively in the shared delivery record. In one atomic operation,
check the latest cycle status, frozen input, trigger, authority, count and
remaining budget against these rules and persist the charge. Only the successful
claimant may launch, once for that reservation. Reconcile uncertain ownership
or status before proceeding. Never reuse a charge for another launch.

Keep only one active cycle per delivery, from reservation through qualification
and verification. Resume it on handoff. Resuming sealed candidates, qualifying
tests, repeating execution and reviewing the resulting commit cost no new cycle.
Before any follow-up, record the prior cycle’s completion, failure or confirmed
cancellation. Require new evidence that it cannot cover the current need.
Identify the changed requirement or implementation, weakened evidence, failed
generation, gap left after qualification or unresolved reviewer objection.
A duplicate request for the same input and trigger is insufficient.
Follow the skip and corrected-wording rules below when a reviewer objects.
At the limit, stop before another launch. Report the unresolved trigger,
evidence and next check. Only explicit maintainer authorization for that next
cycle extends the budget. Exhaustion never grants a pass or a skip. Apply
[blocked delivery](#blocked-delivery) to every remaining finding and failed
check. A required run cannot be deferred.

When a run is required, a fresh context writes candidate tests using only the frozen contract
and public API. Run them against the real implementation. The contributor's workflow supplies
the procedure. Eligible regressions are promoted into `verification/contract-tests/` under its
`AGENTS.md` and the [hidden suite access rules](#hidden-contract-recovery).

### Finish the current run

If no candidate qualifies, record every disposition and verify the unchanged
input. Record that input commit as the verified output for later report reuse.
Close the run only with a verified passing report, all required checks passed
and no unresolved gap or objection. An empty candidate set alone proves nothing.

Treat a promotion commit as output of the current run **only** when all of these hold.

1. The frozen input is its ancestor. The entire intervening range contains only
   qualified additions from this run and the required registration metadata.
   Match each output to the sealed candidate and approved adaptation. Preserve
   production, requirements, fixtures, selection and all prior evidence.
2. Before committing candidates, adjudicate them together. Each adds distinct
   coverage, has an observable outcome required by the public contract, passes on
   the real implementation and rejects the intended reversal with exact restoration.
   Check stability under legal schedules. Record exclusions. An invalid candidate
   cannot hide a product failure or an uncovered requirement.
3. Verify the exact committed output, including clean execution, metadata,
   formatting, retention, execution evidence and independent review of the complete
   change. Record the frozen input, final SHA, reviewer confirmations and verified
   report. Keep the frozen manifest unchanged. Bind its digest, cycle and
   verified output tree in a separate independent record. Keep restricted
   evidence isolated.

With these conditions satisfied, no unresolved gap or objection and a verified
passing report, **stop**. Recording the promoted tests in Git alone cannot
trigger another generation. This is part
of the required run and needs no separate skip. If qualification is disputed,
resolve it against the frozen contract before committing. Recheck revised outputs.
A missing check blocks finalization. A genuine semantic change or unresolved
coverage gap goes through the threshold and budget again. Apply the reuse rule
below to changes outside this verified output.

### Decide whether generation is required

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
work. The independent reviewer must explicitly confirm the skip against the complete
diff. Record the reviewer, range and confirmation in the PR description's Verification
section or, for direct delivery, in the delivery report. A PR comment is unnecessary.
If the author or any reviewer cannot establish eligibility, or a reviewer questions or
rejects the skip, use **Run required** for that revision. An unreviewed or unrecorded
skip cannot pass.

**Corrected wording.** If the only trigger was a review objection to wording, the author
may correct it before starting the run and ask for reassessment of the recorded skip.
The entire change must be a documentation clarification. The unattended issue runner
cannot reassess. In the normal re-review, every required reviewer must check the full
corrected range, explicitly resolve the objection and confirm that library requirements,
behavior and evidence are unchanged and no trigger remains. Record the
objection and its resolution with the skip. Otherwise run the verification. Reassessment
cannot clear a failed or blocked check.

A required run has no waiver. It runs after the initial commit, so its frozen scope is committed.
If an external blocker persists after one retry, record the exact cause within the applicable
access rules, list it for the maintainer and follow [blocked delivery](#blocked-delivery).
Fix any failure caused by the change before handoff. A run passes only on its own final pass
verdict. A failed, blocked, inconclusive or missing result does not pass. For commits
after the verified output, reuse the report only when the frozen scope still
covers the semantic diff and independent reviewers confirm each later change
is skip-eligible. Otherwise apply the generation budget and rerun. Never rewrite
frozen inputs to make an old result cover a new head.

Running this verification for every mechanical API or documentation edit was rejected because
its cost buys no new behavioral evidence. Letting diff size or the implementer alone waive the
run was rejected because small semantic changes can be high-risk and correlated implementation
and test assumptions are the blind spot this gate addresses.

## Who May Update a PR <a id="pr-ownership"></a>

For an existing PR, verify assignment before preparing changes and before each
operation below. During a branch update repeat both checks, comparing fetched tips
with the recorded ones. A check alone never authorizes a write. Runner branches
(`auto/issue-*`) follow [issue automation](../design/issue-automation.md#execution-and-gates).

| Requested operation | Check and limit |
| --- | --- |
| Refresh a description | Match the PR, repository, branch and published SHA to the evidence. Reread the description and reconcile concurrent edits. Update only the authorized text. |
| Hand off for review | Verify the intended base and head. Label unpublished commits explicitly. Sending a separate message requires authorization. |
| Watch requested CI | Match the requested delivery to its pushed SHA. Follow [Remote CI](#remote-ci). |
| Change the PR branch | Perform both checks below. Use [PR rebase](#pr-rebase) for local synchronization and [PR branch push](#pr-branch-push) for publication. |

Description refresh, review hand-off and CI watch must never initiate a rebase
or push. If the target has changed, stop that operation and report the mismatch.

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

For direct changes under the [delivery path](#delivery-path),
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

These steps prepare a local branch update. They never publish it.

1. Run both [ownership checks](#pr-ownership). Integrate missing remote commits
   and verify that the recorded remote PR tip is an ancestor of the local head
   before rebasing. Stop and report if either operation fails.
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

### PR branch push <a id="pr-branch-push"></a>

Only a delivery that calls for a PR branch update may publish the prepared
commits. After the applicable [review](#review) and [verification](#scope-gates),
respect [blocked delivery](#blocked-delivery). Recheck both
[ownership conditions](#pr-ownership) on the final head. Compare the newly
fetched tips with those recorded before preparation. Stop on any mismatch
or if the local head differs from the reviewed head.

Set `ref` to the PR's full branch ref (`refs/heads/<branch>`) and `recorded_sha`
to the remote PR tip recorded at the start of [preparation](#pr-rebase).
Push only that branch with
`git push --no-follow-tags --force-with-lease="$ref:$recorded_sha" origin "HEAD:$ref"`.
Verify the published SHA, then follow the description refresh row above.
If a required tooling disclosure is missing or stale, report the incomplete
handoff and withhold readiness and merge recommendations until the published
description is verified. Respect existing limits on edits and state changes.

### Unattended issue runner

In `scripts/issue-agent.py` sessions commit locally only. The runner pushes `auto/issue-*`,
opens a PR into the current development line and merges only after its own gates.
Read `design/issue-automation.md`. This overrides direct push.

### Remote CI <a id="remote-ci"></a>

For direct pushes and PRs, the required local preflight, reviews and delivery
steps are sufficient. Waiting for every remote run adds time and cost after local verification.
Pending or unobserved remote checks alone do not hold a PR in draft or delay the final
report. Existing merge and release gates still apply.

- If you are still working when roughly 20 minutes or more have elapsed since your push,
  prefer one status check for that exact commit. Use an available result from the PR if it
  covers that commit. Do not wait, set a timer or poll to reach this point.
- Report local results separately from any remote status observed. A watch alone
  authorizes observation only. During an assigned delivery, fix failures caused by
  that change through the normal delivery path. Never watch, retry or fix a different
  delivery's checks.
- Only when the user requests a watch, run `python3 scripts/watch-delivery-ci.py <sha>`
  through completion for the pushed commit. Report any remaining blocker and its cause.
  Watch a replacement tip only if the request also covers that delivery.
