# PIT audit: core logging moves to slf4j-api (2026-12-05)

## Applicability and scope

The production change moves core logging from `java.util.logging` to `org.slf4j.Logger`, selects
late-failure levels with `acknowledgesCancellation`, shares quiet error logging in
`TaskObservation`, and preserves the interrupt-delivery and handoff-Error ordering contracts. The
observable logging contract is which records appear, at which level, with which throwable, and the
requirement that a failing backend never changes a result (`adr/0017-slf4j-core-logging.md`).

The final run used commit `d70afc3bcdf6cf5537797deb7fa53812b38b806d`, JDK 25.0.4.1, PIT 1.30.2,
and no history input. The checkout contained only the unrelated untracked `tools/` directory.

- Target classes: the ten changed production classes and their nested implementations:
  `AdoptedSource*`, `CancellationHooks*`, `CancellationToken*`, `ExecutionPhaseHintFuture*`,
  `ExecutorWaitGraph*`, `Par*`, `ParRuntime*`, `SlidingWindowSubmitter*`, `TaskGroup*`, and
  `TaskObservation*`. The `Par*` and `TaskGroup*` patterns also match neighbouring root-package
  types. `Checkpoints` changed only in Javadoc.
- Target tests: all root-package tests, `io.github.monadrome.parallelinscope.*`. This deliberately
  expands the earlier narrow logging-only selection so collaborator and caller-facing tests can
  kill mutants.
- Mutators: `CONDITIONALS_BOUNDARY`, `NEGATE_CONDITIONALS`, `INCREMENTS`, `INVERT_NEGS`,
  `NULL_RETURNS`, `FALSE_RETURNS`, `TRUE_RETURNS`, `PRIMITIVE_RETURNS`, `EMPTY_RETURNS`, and
  `VOID_METHOD_CALLS`.
- Exclusions: PIT's default `avoidCallsTo` does not mutate SLF4J or JUL calls themselves. Fresh
  provider reverse verification below covers removal of the logging backend's observable records.
  Demo, integrations, and standalone consumers are outside core PIT and ran in the consumer matrix.
- Exact command, revision, timestamps, and environment: `run-meta/final.txt`. Raw XML, console log,
  and process heartbeats are `reports/final.xml`, `logs/final.log.gz`, and
  `logs/final-process-monitor.log.gz`.

The older `base.xml` and `head.xml` remain archived for historical comparison only. The old head is
not final evidence: later commits changed executable code and tests as well as documentation.

## Final raw results

| Run | Role | XML | Mutants | Raw statuses |
| --- | --- | --- | --- | ---: |
| `d70afc3b` | final evidence | `reports/final.xml` | 680 | 624 KILLED, 31 SURVIVED, 12 NO_COVERAGE, 13 TIMED_OUT |
| `6cce92c5` | historical head only | `reports/head.xml` | 758 | 539 KILLED, 84 SURVIVED, 109 NO_COVERAGE, 26 TIMED_OUT |
| development base | historical comparison only | `reports/base.xml` | 757 | 534 KILLED, 86 SURVIVED, 109 NO_COVERAGE, 28 TIMED_OUT |

Maven exited 0. PIT's console headline `Killed 637` includes all 13 raw `TIMED_OUT` entries because
their XML has `detected='true'`; this audit preserves them as 624 `KILLED` plus 13 `TIMED_OUT`
rather than rewriting the raw statuses. The XML root's `<mutations partial="true">` is PIT's
coverage-report flag, not evidence that the run was interrupted. Raw counts are also frozen in
`run-meta/final-raw-counts.txt`.

`reports/final-non-killed.tsv` preserves every non-killed identity and its old-base comparison.
`reports/final-dispositions.tsv` adds a disposition, evidence, and next action to every one of the
56 entries. No non-killed entry is omitted from the audit.

## Added-line mutations

Six final mutants are on lines added by the PR. Five are `KILLED`; one is proven equivalent below.

| Class and method | Mutation | Final status |
| --- | --- | --- |
| `SlidingWindowSubmitter$RefillDriver#handoff` | remove initial-window `failRemainingAsSubmissionFailures` synthetic access, index 57 | KILLED |
| the same | remove initial-window `settleFailure`, index 67 | SURVIVED; equivalent |
| the same | remove initial-window logging synthetic access, indexes 89,75 | KILLED |
| the same | remove refill `abandonRemaining` synthetic access, index 177 | KILLED |
| the same | remove refill `settleFailure`, index 182 | KILLED |
| the same | remove refill logging synthetic access, indexes 204,190 | KILLED |

The equivalent survivor is the **initial-window** `settleFailure` at final source line 296, not the
refill call at line 322. The refill removal is independently killed.

### Equivalence proof for initial-window `settleFailure`

The initial-window catch first settles every affected element with
`failRemainingAsSubmissionFailures`, then assigns `initialFailure = failure` before the mutated
call. `submitAll` subsequently tests `driver.initialHandoffFailure()` and returns a `TaskBatch`
with `Futures.immediateVoidFuture()`. It returns before reading `driver.signal()` and before
registering the listener that can call `abandonUnclaimed`. Consequently the internal signal's
exception or success value has no caller-visible observer on this path.

Removing the call also leaves `settled` false temporarily, but it cannot enable another executor
handoff: `nextIndex` has already passed the failed claim, every unclaimed element from that index
was settled by `failRemainingAsSubmissionFailures`, and any later completion-driven `drain` reaches
`handoff` with `task.isDone()` true. That branch only performs idempotent abandonment and settles
the still-unexposed internal signal; it never submits another element. Earlier claims are not
revisited. Thus original and mutated code have the same public results, submission-canceller,
execution-exit, logging, and executor-handoff behavior for the permitted completion interleavings.

As a supporting check, removing exactly that call and running
`initialWindowHandoffErrorFailsEveryElementAsSubmissionFailure` plus both
`initialWindowHandoffErrorSurvivesABrokenLogHandler` cases produced 3/3 passes
(`logs/initial-settle-failure-equivalence.log`). The production source was then restored exactly;
the restored initial and refill handoff controls produced 6/6 passes (`logs/handoff-restored.log`).
The control runs support, but do not replace, the control-flow proof.

## Other survivors and no-coverage entries

These entries are not used as evidence that the logging change works, and they are not silently
called equivalent. The per-entry identities and comparisons are in the two TSV reports.

| Final raw state | Count | Comparison and disposition |
| --- | ---: | --- |
| SURVIVED | 19 | The same survivor exists in the archived old-base run. Retained as unresolved class-wide mutation gaps. |
| SURVIVED | 5 | Old base was NO_COVERAGE. The broader final selection now reaches the site but does not detect the mutation; this is a coverage improvement, not a kill. |
| SURVIVED | 6 | No key-comparable old-base mutant remains after implementation/index changes. They are not assumed pre-existing or equivalent and require focused classification. |
| SURVIVED | 1 | The added-line initial-window `settleFailure` equivalent proved above. |
| NO_COVERAGE | 9 | The old base also has NO_COVERAGE. These remain unresolved class-wide coverage gaps. |
| NO_COVERAGE | 3 | No key-comparable old-base mutant. Selection or an enforcing unreachable invariant still needs a focused audit. |

The next action for every unresolved survivor or no-coverage entry is recorded in
`reports/final-dispositions.tsv`: strengthen a contract-level assertion and rerun, prove
equivalence, or prove unreachability. Until then a class-wide pass is not claimed.

## Raw timeouts

Thirteen final mutants are `TIMED_OUT`: eight also timed out in the old-base run and five were
`KILLED` there. They affect `TaskGroup`, `ParRuntime`, `ParRuntime$DispatchingScheduledExecutorService`,
`SlidingWindowSubmitter$RefillDriver`, and `CancellationHooks$WaitWindow`; exact mutation keys are
in `reports/final-dispositions.tsv`.

No focused repeat with a source-level liveness argument and an unmutated control was completed for
these entries. They therefore remain **unresolved class-wide timeouts**, not accepted
mutation-induced liveness failures. In particular, a status flip from old-base `KILLED` is not
hidden by the historical comparison. The final class-wide result is inconclusive until each has a
focused disposition.

## Fresh logging reverse verification

At the final head, replacing only the test-scope `slf4j-jdk14` provider with `slf4j-nop` made the
record-capture tests fail as expected:

- `LateFailureLoggingTest`: 17 run, 16 failures;
- `CancellationHooksTest`: 26 run, one failure and one error;
- total: 43 run, 17 failures and one error (`logs/slf4j-nop-reverse-final.log`).

Restoring `slf4j-jdk14` made all 43 pass (`logs/slf4j-provider-restored-final.log`). The POM was
restored exactly. This verifies that the final tests observe records emitted through SLF4J rather
than passing independently of the provider.

## Status

- **Added-line scope: pass.** Five added-line mutants are killed and the remaining survivor has an
  explicit observable-equivalence proof. Fresh provider reverse verification also passes.
- **Whole selected-class scope: inconclusive.** Thirty unresolved survivors, twelve no-coverage
  entries, and thirteen raw timeouts retain the dispositions and next actions in the TSV report.
  This is a class-wide limitation for maintainer review, not an all-killed or fully green PIT claim.
