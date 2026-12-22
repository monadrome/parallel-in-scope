# PIT audit: core logging moves to slf4j-api (2026-12-05)

## Applicability and scope

The production change moves core logging from `java.util.logging` to `org.slf4j.Logger`, selects
late-failure levels with `acknowledgesCancellation`, shares quiet error logging in
`TaskObservation`, and preserves the interrupt-delivery and handoff-Error ordering contracts. The
observable logging contract is which records appear, at which level, with which throwable, and the
requirement that a failing backend never changes a result ([logging](../../design/task-group-api-and-options.md#logging)).

The final run used commit `d70afc3bcdf6cf5537797deb7fa53812b38b806d`, JDK 25.0.4.1, PIT 1.30.2,
and no history input. The checkout contained only the unrelated untracked `tools/` directory.

- Target classes: the ten changed production classes, each by exact name plus its `$*` nested
  implementations: `AdoptedSource`, `CancellationHooks`, `CancellationToken`,
  `ExecutionPhaseHintFuture`, `ExecutorWaitGraph`, `Par`, `ParRuntime`, `SlidingWindowSubmitter`,
  `TaskGroup`, and `TaskObservation`. These are not wildcards over the root package, so the final run
  mutates no neighbouring type such as `TaskGroupResult`. `Checkpoints` changed only in Javadoc.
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

The equivalent survivor is the **initial-window** `settleFailure` call, not the refill call. The
refill removal is independently killed.

The table counts only new code. One more final survivor sits on a new-side line that carries moved
code: removing `LockSupport.parkNanos` in `ExecutionPhaseHintFuture#awaitInterruptDelivery`, line
345. `bbfe8376` extracted the existing delivery wait loop from `run()` into that method without
changing it. A manual source crosswalk finds the same call site in the older runs: `base.xml` records
its removal as `NO_COVERAGE` (`run`, line 266) and `head.xml` as `SURVIVED` (`run`, line 267). The
automated key comparison cannot match moved code, so `reports/final-dispositions.tsv` keeps this
entry `ABSENT`/`ABSENT`, `changedLine=False`, and unresolved; the crosswalk is context, not a
reclassification. Without the park the wait becomes a busy spin that still ends when the delivery
finishes, so no test observes it. It is not claimed equivalent. Killing it would need a test that
observes CPU use or scheduling while a delivery is in progress.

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

## Raw timeouts and the focused rerun

Thirteen final mutants are `TIMED_OUT`: eight also timed out in the old-base run and five were
`KILLED` there. They affect `TaskGroup`, `ParRuntime`, `ParRuntime$DispatchingScheduledExecutorService`,
`SlidingWindowSubmitter$RefillDriver`, and `CancellationHooks$WaitWindow`; exact mutation keys are
in `reports/final-dispositions.tsv`. The final run alone did not attribute them, so a focused rerun
with logs, thread dumps, and an unmutated control followed.

### Focused rerun

- Revision `1f303463`, the PR branch rebased onto the development line. Production code and
  `core/pom.xml` are identical to `d70afc3b` (`git diff d70afc3b 1f303463 -- core/src/main core/pom.xml pom.xml`
  is empty), so the rerun applies to the same executable code as the final run.
- JDK 25.0.4.1, PIT 1.30.2, no history input, eight workers, `timeoutConstant` 60000 and
  `timeoutFactor` 1.25, the same mutators as the final run, `targetTests` all root-package tests.
  The working tree was clean. Command, scope, and timestamps are in `run-meta/focused.txt`, archived
  verbatim from the run. An earlier launch under JDK 21 was rejected by the Maven enforcer, produced
  no XML, and is not evidence.
- Scope widening: the run selected the classes with the globs `TaskGroup*`, `ParRuntime*`,
  `SlidingWindowSubmitter*`, and `CancellationHooks*`. The first two also match `TaskGroupResult`,
  `TaskGroupReport`, `TaskGroupDefinition`, and `ParRuntimeSnapshot`, which the PR does not change
  and the final run did not mutate. They add 69 mutants, and the scope line in `run-meta/focused.txt` does not mention them.
  Their survivors are group E below and are not evidence about this PR.
- Raw counts, `reports/focused.xml` (`run-meta/focused-raw-counts.txt`): 418 mutants, 363 KILLED,
  25 SURVIVED, 9 NO_COVERAGE, 21 TIMED_OUT. All 21 timeouts have `detected='true'` and
  `numberOfTestsRun='0'`. Maven exited 0. PIT reports 21 minion exits with `TIMED_OUT` and no
  `MEMORY_ERROR`, `RUN_ERROR`, or crashed minion (`logs/focused.log.gz`). PIT's headline
  `Killed 384` counts the 21 detected timeouts.
- Unmutated control: `mvn -o test` at the same production code, JDK 25, 3476 tests and 5 Lincheck
  tests, 0 failures (`logs/focused-unmutated-control.log.gz`). The checkout held only the evidence
  files of this audit as uncommitted changes.
- Heartbeats and thread dumps: `logs/focused-process-monitor.log.gz` and five
  `logs/focused-minion-<pid>-jstack.txt.gz`. A minion cannot be tied to a mutant from these logs, so
  the dumps are supporting evidence only and identify no mutant.
- The comparison matches mutants on class, method, descriptor, line, mutator, indexes, blocks, and
  description (`run-meta/focused-compare.py`, output `run-meta/focused-compare.out`). Per-entry
  dispositions of all 55 non-killed rerun entries are in `reports/focused-dispositions.tsv`.

Transitions of the 349 mutants present in both runs, final run to rerun:

| Final | Rerun | Count |
| --- | --- | ---: |
| KILLED | KILLED | 295 |
| KILLED | TIMED_OUT | 11 |
| KILLED | SURVIVED | 1 |
| SURVIVED | SURVIVED | 20 |
| NO_COVERAGE | NO_COVERAGE | 9 |
| TIMED_OUT | TIMED_OUT | 10 |
| TIMED_OUT | KILLED | 3 |

### Dispositions

**A. Ten timeouts reproduce: expected mutation-induced liveness.** The mutant, not the production
code, removes the progress the waiting test depends on. Raw status stays `TIMED_OUT`.

| Mutant | Mechanism |
| --- | --- |
| `TaskGroup#prepare`, negated combine-slot null check | The execution-exit tracker expects one more exit than a group without a combine slot produces, so its signal never settles. |
| `ParRuntime#awaitQuiescence`, removed `Monitor.leave` | The monitor stays held, so a later `enter` by another thread blocks. |
| `ParRuntime#lambda$trackExecutions$0`, removed `Monitor.leave` | Same effect in the execution-signal listener. |
| `ParRuntime#enterAdmission`, negated post-increment closed check | An open runtime decrements and retries forever, so the loop never returns. |
| `ParRuntime$DispatchingScheduledExecutorService#lambda$schedule$0`, removed `ExecutorService.execute` | The scheduled action is never dispatched, so deadline and timeout actions never run. |
| `SlidingWindowSubmitter$RefillDriver#drain`, negated `nextIndex < size` or negated `freeSlots > 0` in the inner `while` | No handoff happens, nothing settles, and the outer return check stays false, so `while (true)` spins. |
| `CancellationHooks$WaitWindow#fire`, negated compare-and-set | The state stays `INTERRUPTING`, so `close()` waits forever. |
| `CancellationHooks$WaitWindow#fire`, removed `AtomicInteger.set` | `INTERRUPTED` is never published, so `close()` waits forever. |
| `CancellationHooks$WaitWindow#close`, negated wait-loop condition | The loop spins whenever the state is `INTERRUPTED` (after `fire()`) or `DONE` (after `disarm()`). |

Each row was checked against the source at `1f303463`. The per-mutant argument and the evidence
fields required by `.agents/skills/contract-first-assurance/references/mutation-dispositions.md`
are in the evidence column of `reports/final-dispositions.tsv` and `reports/focused-dispositions.tsv`:
the same mutant timed out again, the unmutated suite passes, XML, log, and heartbeat evidence is
complete, no memory or worker failure appears in the log, and the source-level invariant is stated.
Independent approval: a read-only DeepSeek seat (`deepseek/deepseek-flash` through `codex exec
--sandbox read-only`) reviewed the ten classifications on 2026-12-06 and returned APPROVE WITH
CHANGES. It answered "hangs: yes" for all ten after reading the source and checking the mutation
identities in both XML reports. It found the group-C wording and the `close` trigger condition
below imprecise; both are corrected. The GLM seat was tried first and was blocked by its usage quota.

**B. Three final timeouts are detected on rerun.** `ParRuntime#enterAdmission` (negated closed check
at the loop entry) was KILLED by `ParRuntimeTest#topLevelBatchWithInheritedTimeoutIsRejectedWithoutAnEnclosingTask`.
Both mutants of the `RefillDriver#drain` return check (boundary and negation) were KILLED by
`SlidingWindowSubmitterTest#cancellingSubmitterAbandonsRemainingElements`. The raw final status stays
`TIMED_OUT`; no liveness acceptance is needed because the rerun detected them.

**C. Eleven final KILLED mutants timed out in the rerun.** They are in `TaskGroup#start`,
`ParRuntime#lambda$submitPreparedGroup$0`, and `SlidingWindowSubmitter` submit, fallback submit,
parallelism, `submitAll`, and the `RefillDriver` drain and handoff. Each either stops members from
starting or reaching the pool, or leaves result futures unsettled, so a test that waits for a result
without a bound blocks. In the final run one of the first two selected tests failed fast and killed each one: five with
`numberOfTestsRun='1'` and six with `'2'` (killing tests are in `reports/focused-dispositions.tsv`). In the rerun the first selected test never
returned (`numberOfTestsRun='0'`). PIT orders tests by timings from its coverage phase, and these
timings differ between runs. Their status of record is the final run's `KILLED`; the rerun timeout is
not evidence against that status and is not accepted as a kill by itself. It does show that a
selected test can block without a bound under these mutants when it runs first.

**D. One mutant went from KILLED to SURVIVED.** `SlidingWindowSubmitter#submitAll`, the boundary on
the remaining-count check, is unchanged by the PR. It SURVIVED in `base.xml` and `head.xml` (83
tests), was KILLED in the final run by `installsSubmissionScopeForInitialAndSlidingWindowSubmissions`,
and SURVIVED in the rerun (252 tests). That test builds a window of two tasks at parallelism one, so
the remaining count is one and the boundary mutant cannot change that path. The final-run kill is
incidental, most likely from the test's one-second waits under eight workers. It is recorded as a
pre-existing survivor and is not claimed equivalent: it is unproven that the signal is always settled
when the remaining count is zero, including when cancellation races the initial drain. The final
run's 624 `KILLED` therefore includes one incidental kill.

**E. Four survivors in classes the PR does not change**: the boundary in `TaskGroupResult#checkIndex`,
the removed `checkIndex` call in `TaskGroupResult#resultAt`, the negation in `TaskGroupReport#orThrow`,
and the null return in `TaskGroupDefinition#admitCancellation`. They are out-of-scope observations
caused by the wider globs, not gaps in this PR.

**F. Consistency checks.** The only non-killed rerun mutant on a line the PR changed is the removed
initial-window `settleFailure` in `RefillDriver#handoff`; it is still SURVIVED and is the proven
equivalent above. Every final SURVIVED and NO_COVERAGE entry in the four classes kept its status:
20 and 9.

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
  explicit observable-equivalence proof. The moved `awaitInterruptDelivery` park survivor stays an
  unresolved class-wide entry, as recorded above. Fresh provider reverse verification also passes.
- **Timeouts: pass with accepted exceptions, subject to the approval recorded above.** Ten are
  accepted as expected mutation-induced liveness, three are detected on rerun, and the raw statuses are
  unchanged. If the approval is withdrawn, the ten revert to `inconclusive`.
- **Class-wide survivors and no-coverage entries: nonblocking residual.** Thirty-one survivors
  (including the equivalent one) and twelve no-coverage entries remain with the dispositions and next
  actions in the TSV reports. The maintainer directed on 2026-12-06, quoted verbatim:
  `pit 可以完成当前的内容就行，因为logging对pit的影响不大，其他pit没有开始的话就不用管了`
  ("Just finish the current PIT work. Logging has little effect on PIT. Skip any PIT that has not
  started."). This audit reads that as: finish and adjudicate the two runs, and do not start new
  class-wide audits of the pre-existing survivors and no-coverage entries. Whether that reading is
  right is for the maintainer to confirm. This is not an all-killed or fully green PIT claim.
