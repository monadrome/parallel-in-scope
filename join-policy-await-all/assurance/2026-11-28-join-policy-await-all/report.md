# Contract-first assurance: JoinPolicy.AWAIT_ALL and deterministic scope termination

Run `2026-11-28-join-policy-await-all` used contract-first-assurance 1.5.2 with adapter vformation
1.5.2. Base is `729cb874`, and the frozen head `9bbeee48` covers the thirteen commits from
`2879fa6c` (`fix`, stage A) to `9bbeee48` (`test`). The later commits `d1f3dd7a`, `0c09311a`,
`80bd994e`, `a9e70cd5`, `b8c7e236`, and `96f2c39d` change no production code or core test; review
rounds 5 and 6 covered them. `verification-summary.md` lists every command, log, and count.

## 1. Contracts the change commits to

`contract.md` freezes nine contracts from the `JoinPolicy`, `BatchOptions`, `GroupStart`, and
result Javadoc, the user guide, `design/cancellation-propagation.md` section 1.1,
`design/task-termination-and-scope.md` section 4, and the changelog:

- C-1: declaring the policy. `FAIL_FAST` is the default, withers keep the policy, null is
  rejected, and `GroupStart.joinPolicy` is callable only before the first member and on the
  draft's thread.
- C-2: a batch under `AWAIT_ALL` runs every element to its own outcome, including elements the
  sliding window had not yet submitted, and reports the first failure in input order.
- C-3: deadlines, `cancelOn`, and an enclosing scope's cancellation still cancel an `AWAIT_ALL`
  batch.
- C-4: `mapAndCombine` under `AWAIT_ALL` runs the combiner only when every element succeeded,
  otherwise skips it without waiting for the deadline, and logs no `SEVERE` record for element
  failures.
- C-5: a group under `AWAIT_ALL` keeps every member's result, a direct member cancellation stays
  local, the combine runs only on all-success, and the scope names the first failed member in
  declaration order.
- C-6: the group deadline, `cancelOn`, and a member's own shorter deadline still cancel the group.
- C-7: the scope termination does not depend on settle order under either policy, and a failure
  outranks every cancellation.
- C-8: `FAIL_FAST` behavior is unchanged.
- C-9: the policy is per scope and never inherited.

## 2. Contracts that lack detail

`contract-gaps.md` records seven gaps:

- Cancellation and failure attribution:
  - G-1: the per-member `CancellationReason` under `cancelOn` is not stated publicly. Members read
    `CANCELLED_BY_PARENT_SCOPE` while the scope reads `CANCELLED_BY_CALLER`; candidates 004 and 012
    confirmed it.
  - G-2: the `source()` of a scope-level `DEADLINE_EXCEEDED` or `CANCELLED_BY_CALLER` reason is not
    stated publicly.
- Concurrency:
  - G-3: the public API cannot force two `FAIL_FAST` failures inside the cascade window, so the
    deterministic evidence for C-7 is under `AWAIT_ALL`.
  - G-4: whether a running combine is interrupted by a deadline belongs to the general combine
    contract, not to this change.
- Lifecycle:
  - G-5: the user guide does not say whether `executionExitConfirmed()` can be false after an
    `AWAIT_ALL` scope returns.
- Untested before this run:
  - G-6: a member deadline escalating to its group under `AWAIT_ALL` (now C-0008).
  - G-7: the per-scope rule (now C-0009).

## 3. Candidates with new evidence and their regressions

| Candidate | Contract | New evidence | Regression | Contrary patch that fails it |
|---|---|---|---|---|
| CONTRACT-TDD-013 | C-6 | A member's own shorter deadline still cancels the whole group under `AWAIT_ALL`. | C-0008 | Member deadlines escalate only under `FAIL_FAST` (log 015). |
| CONTRACT-TDD-018 | C-9 | A batch nested in an `AWAIT_ALL` member without its own policy is `FAIL_FAST`. | C-0009 | A nested batch inherits `AWAIT_ALL` (log 019). |

`d1f3dd7a` promoted both regressions into `verification/contract-tests/`, each in its own target
file. The committed bytes, the archives, and the snapshots are identical.

## 4. Candidates not promoted

- Duplicate coverage: 001, 002, 003, 005, 006, 007, 008, 009, 010, 011, 014, 015, 016, and 017.
  `AwaitAllJoinPolicyTest`, `ScopeTerminationOrderTest`, and the existing batch and group tests
  already make the same observations; `candidate-status.csv` names the matching test for each.
- Wrong assumption: 004 and 012. Both expected every member cancelled by `cancelOn` to read
  `CANCELLED_BY_CALLER`. The implementation reports `CANCELLED_BY_PARENT_SCOPE` per member and
  `CANCELLED_BY_CALLER` for the scope, under both policies and before this change. These two are the
  only failures on the real implementation.

## 5. Implementation defects versus test and documentation problems

- The run's candidates exposed no implementation defect.
- Stage A's defect, a scope termination that depended on which member settled first, is
  reproduced by `ScopeTerminationOrderTest`, which fails 2 of 2 on the base (log 034) and passes on
  the head (log 035).
- Independent review found one implementation defect before the frozen head: in round 1,
  `AWAIT_ALL` kept `allAsList` paths that logged ordinary element failures at `SEVERE`.
  `6bd5d76e` fixed it. Round 2's P2 (an `AWAIT_ALL` combine failure no longer cancels scopes nested
  in members) was rejected as unreachable, because a member's nested scopes finish before the
  member settles and the combine runs only after every member succeeded; `e4dc3e01` records that
  argument.
- Review found documentation and test problems, all fixed:
  - Round 1: the `JoinPolicy` Javadoc and `cancellation-propagation.md` 1.1 gave the wrong sibling
    reason for a `FAIL_FAST` direct member cancellation (siblings read `CANCELLED_BY_PARENT_SCOPE`,
    as before the change), `close()` guidance that conflicted with `ParRuntime.close`, a
    cancellation contract still describing the removed cancellation-first derivation, lifecycle
    and adoption contracts without the `AWAIT_ALL` exceptions, and deadline tests that depended on
    wall-clock timing (`6bd5d76e`).
  - Round 2: Javadoc naming a nonexistent `close()` (`e4dc3e01`).
  - Round 4: a delivery ledger that omitted the last test commit (`80bd994e`, `a9e70cd5`).
  - Round 5: a PIT record marked `pass` before the maintainer accepted the pre-existing gaps, and a
    wrong cause for the `final` run's missing nested classes (`b8c7e236`).
- PIT found test gaps in this change, each closed before the frozen head by a test or by removing
  unobservable code (`f6c8797f`, `e4dc3e01`, `9bbeee48`).
- Test fragility outside this change: the first attempt of the `final` PIT run aborted because
  `ParRuntimeQuiescenceTest#awaitQuiescenceAfterCloseWaitsOutStillRunningExecutions` did not pass
  without mutation once.

## 6. What the code needs fixed

Nothing in this change. One design item is reported for separate follow-up: the group and the
batch skip their `AWAIT_ALL` combine with two mechanisms (refactoring finding R1, deferred because
merging them changes the convergence barrier ordering).

## 7. What the documentation and contracts need added

- Say in the user guide's request-cancellation section that members read
  `CANCELLED_BY_PARENT_SCOPE` while the scope reads `CANCELLED_BY_CALLER` (G-1).
- State the `source()` of scope-level deadline and caller reasons (G-2).
- State whether `executionExitConfirmed()` can be false after an `AWAIT_ALL` scope returns (G-5).

## 8. Verification results

- Passed:
  - The full suite, the related tests, the regression test (failing on the base, passing on the
    head), and formatting.
  - Documentation: doc references, links, English docs, ADRs, design routes, proposals, the
    project baseline, worktree skills, verification integrity, the skill package, and a strict
    MkDocs build. The protected change to `scripts/check-verification-integrity.py` has the
    maintainer's code-owner approval.
  - Race claims, all `PROVEN` on a fresh run.
  - The consumer and demo on JDK 8; CI covers the wider matrix.
  - Regression metadata, tests, and execution for C-0008 and C-0009.
  - The refactoring review, with uncovered shards.
  - Independent review: six rounds. Rounds 1 and 2 had two seats (DeepSeek V4 Pro and GLM-5.4);
    rounds 3, 4, and 6 had one DeepSeek V4 Pro seat; round 5 had one GLM-5.4 seat. Rounds 1, 2, 4, and 5 found
    defects that later commits fixed; one round-2 finding was rejected with reasons. Round 6 reviewed `b8c7e236` and `96f2c39d` and reported no findings.
- Inconclusive: PIT. Reason: the host adapter allows only `TIMED_OUT` under `EXPECTED_MUTATION_LIVENESS`, so the
    nineteen pre-existing `SURVIVED` and `NO_COVERAGE` entries have no adapter-allowed disposition and
    the manifest cannot record them as accepted exceptions. The repository rule in
    `verification/pit.md` is met by the maintainer's disposition; the assurance rule is not.
    (Revised 2026-11-29 after merge; the run originally claimed PASS WITH ACCEPTED EXCEPTIONS.)
  - The four `TaskGroup` `TIMED_OUT` entries are accepted as `EXPECTED_MUTATION_LIVENESS`, with the
    approval of review round 5; the focused rerun kills all four.
  - On 2026-11-29 the maintainer accepted the nineteen pre-existing `SURVIVED` and `NO_COVERAGE`
    entries as residual nonblocking limitations.
- Failed steps kept as evidence:
  - Candidate compilation (log 011).
  - The candidate run (log 013, candidates 004 and 012).
  - The two contrary-patch runs (logs 015 and 019), which failed as intended.
  - The regression test on the base (log 034), which failed as intended.
- Blocked or inapplicable: none.

## 9. Remaining uncertainty

- Under `FAIL_FAST`, two failures in one batch need both to land inside the cascade window, which no
  public test can force (G-3).
- The nineteen accepted pre-existing PIT gaps stay untested.
- The refactoring review ran no detector for shards C 2-4, D 2, S 2, V 2, and T 2-3. Adversarial
  review covered those files.
- The consumer gate ran locally on JDK 8 only; the other JDKs rely on CI for the pushed head.
- The sanitizer, generation, and promotion steps were launched without the command wrapper, so
  their manifest argv is reconstructed from the frozen prompts and log headers.

## Improvements, in order

1. Confirmed production defects: none open.
2. Missing contracts: G-1, G-2, and G-5.
3. Tests and reverse verification: a later change can add seams for the nineteen accepted PIT gaps.
4. Duplicates: the fourteen duplicate candidates were not promoted, and no existing test or
   contract needs merging.

Final gate: INCONCLUSIVE
