# Deadline-aware checkpoints and `Checkpoints.onCancellation`: PIT record, 2026-12-03

This record covers mutation testing for the change that makes every `Checkpoints` blocking adapter
deadline-aware, wakes waiting adapters through a per-call interrupt window, and adds
`Checkpoints.onCancellation`. The evidence is archived under
[`2026-12-03-deadline-aware-checkpoints/`](2026-12-03-deadline-aware-checkpoints/README.md). Every
count below comes from its raw XML; PIT's console headline folds `TIMED_OUT` into its killed count.

## Applicability and contract

PIT applies: the change edits executable production code in the shared cancellation, interruption,
and attribution mechanisms. The contracts are `design/interruption-contract.md` section 2.5 (adapters
wait at most the remaining deadline; a window interrupt lands before the adapter returns; hooks fire
once, only for cancelled states, and are disarmed at execution exit) and the attribution rules in
`design/cancellation-model.md` (a value or `Exception` after an abort reads the cancellation).

## Scope and configuration

- Production classes, in six serial partitions, each with its nested classes:
  - `p1-checkpoints`: `Checkpoints*`, `CancellationHooks*`;
  - `p2-engine`: `ScopedCallable*`, `TaskExecutionContext*`, `ExecutionPhaseHintFuture*`,
    `TaskSubmissions*`, `TokenOutcomes*`;
  - `p3-settle`: `Task`, `Task$*`, `ImmediateResult*`, `TaskObservation*`;
  - `p4-token`: `CancellationToken`, `CancellationToken$*`;
  - `p5-par`: `Par`, `Par$*`;
  - `p6-group`: `TaskGroup`, `TaskGroup$*`.

  Together they cover every changed executable class. `Par` and `TaskGroup` changed only in their
  attribution paths; `CancellationToken` gained the ancestor backstop.
- Tests: `io.github.monadrome.parallelinscope.*` for every partition; the `pitest` profile excludes
  `*LincheckTest`.
- Mutators: `CONDITIONALS_BOUNDARY`, `NEGATE_CONDITIONALS`, `INCREMENTS`, `INVERT_NEGS`,
  `NULL_RETURNS`, `FALSE_RETURNS`, `TRUE_RETURNS`, `PRIMITIVE_RETURNS`, `EMPTY_RETURNS`,
  `VOID_METHOD_CALLS`. Profile defaults: 8 threads, timeout constant 60000 ms, factor 1.25.
- Toolchain: OpenJDK 25.0.4.1, Maven 3.9.11 offline, PIT 1.30.2. No run used a history input.
  Revision `6130a33c`, the final code and test commit, with no uncommitted input. Commands are in
  `run-meta/`.

| Label | Target classes | Target tests | Mutants | Raw statuses |
| --- | --- | --- | ---: | --- |
| `p1-checkpoints` | as above | root package | 163 | 141 `KILLED`, 7 `SURVIVED`, 15 `TIMED_OUT` |
| `p2-engine` | as above | root package | 132 | 124 `KILLED`, 5 `SURVIVED`, 3 `NO_COVERAGE` |
| `p3-settle` | as above | root package | 83 | 80 `KILLED`, 3 `SURVIVED` |
| `p4-token` | as above | root package | 76 | 74 `KILLED`, 2 `SURVIVED` |
| `p5-par` | as above | root package | 54 | 54 `KILLED` |
| `p6-group` | as above | root package | 178 | 162 `KILLED`, 8 `SURVIVED`, 7 `NO_COVERAGE`, 1 `TIMED_OUT` |
| `focused-timeouts` | `Checkpoints*`, `CancellationHooks*` | `CheckpointsDeadlineTest`, `CheckpointsTest`, `CancellationHooksTest` | 125 | 91 `KILLED`, 6 `SURVIVED`, 2 `NO_COVERAGE`, 26 `TIMED_OUT` (mutators `NEGATE_CONDITIONALS`, `FALSE_RETURNS`, `VOID_METHOD_CALLS`; timeout constant 15000 ms) |
| `focused-taskgroup` | `TaskGroup` | `TaskGroupExecutionExitTest`, `TaskGroupAdoptedFutureTest`, `AwaitAllJoinPolicyTest` | 95 | 70 `KILLED`, 14 `SURVIVED`, 7 `NO_COVERAGE`, 4 `TIMED_OUT` (mutator `NEGATE_CONDITIONALS`; timeout constant 15000 ms) |

The two focused runs only attribute the full runs' timeouts; their own survivors come from their
narrow test selection and are not evidence for or against the full scope.

Earlier runs during the change found survivors on new lines that are now killed. Each was closed by
a contract test, reverse-verified by applying the mutant by hand:

- the untimed `checkJoin` blocking in the JDK join;
- a timed adapter restoring the interrupt flag when a deadline committed on another thread ends it;
- an adapter throwing as soon as an uninterruptible wait ends after a cancellation;
- the entry re-check releasing the window it opened;
- execution exit disarming aborts that a running commit has not reached, and releasing every hook;
- a registration closed by another abort during the commit not running;
- the ancestor backstop propagating to the member's children;
- both abort branches of the group's member classification.

## Dispositions: mutants on lines this change added or modified

### `TIMED_OUT`: expected mutation-induced liveness failures

All 15 `p1-checkpoints` timeouts are on new lines. Each is `TIMED_OUT` again in
`focused-timeouts`, which runs only the three deterministic adapter and hook test classes; the
unmutated suite passes (3469 tests at `6130a33c`). Each mutant removes the only way out of a wait
loop or a spin, so the hang follows from the source:

| Mutant | Liveness mechanism |
| --- | --- |
| `Checkpoints#awaitUntil`, negated `wait.ended()` | Once the limit is reached the loop never returns: every further JDK wait has zero time and reports not done. |
| `Checkpoints#checkGet` (timed), negated `wait.ended()` | Same loop in the timed future adapter. |
| `Checkpoints#checkAwait` latch lambda, `false` for the untimed `latch.await()` | A latch at zero is reported as not reached, and the adapter awaits it again without end. |
| `Checkpoints#checkAwait` condition lambda, `false` return | A signaled condition is reported as not signaled; the adapter waits for another signal until its own timeout, longer than the mutant budget. |
| `Checkpoints#checkAwaitTermination` lambda, `false` for the untimed await | A terminated executor is reported as running, and the adapter awaits it again without end. |
| `Checkpoints#checkJoin` lambda, negated `!thread.isAlive()` | A dead thread is reported alive, and the join repeats without end. |
| `Checkpoints#checkPut` lambda, removed `BlockingQueue::put` | The element is never inserted; the consumer under test waits without end. |
| `Checkpoints#checkPut` lambda, `false` return | A completed put is reported as not done, so the adapter puts again and blocks on the full queue. |
| `Checkpoints$Wait#begin`, negated `callerNanos == UNBOUNDED` | A bounded caller timeout becomes unbounded, so a timed adapter waits until the deadline or the event. |
| `Checkpoints$Wait#ended`, both negated conditions of the caller-limit test | The caller's limit never reads as reached, so the loop retries a zero-time wait without end. |
| `Checkpoints$Wait#ended`, negated `if (callerLimitReached)` | Same: a reached limit is treated as not reached. |
| `Checkpoints$Wait#ended`, `false` for the caller-limit return | Same. |
| `Checkpoints$Wait#nextNanos`, negated `callerDeadline == UNBOUNDED` | A bounded caller limit is ignored, so a timed adapter waits until the deadline or the event. |
| `CancellationHooks$WaitWindow#fire`, negated `compareAndSet(WAITING, INTERRUPTING)` | The winning call returns at once and leaves the window in `INTERRUPTING`, so the adapter's `close()` spins forever. |

Disposition: **expected mutation-induced liveness failure** (`EXPECTED_MUTATION_LIVENESS`). The raw
statuses stay `TIMED_OUT`.

### `SURVIVED`: equivalent mutants

- `Checkpoints#awaitUntil`, `true` returned for `return true`, and `false` returned for both
  `return false` statements: each mutant replaces a constant with the same constant.
- `Checkpoints$Wait#begin`, `callerNanos <= 0` changed to `< 0`: at zero both branches give the same
  deadline, because `Deadlines.after(now, 0)` is `now`.
- `CancellationHooks$WaitWindow#close`, removed `Thread::yield`: the spin still ends, because
  `fire()` publishes `INTERRUPTED` in a `finally` block; only scheduling changes.
- `CancellationHooks$WaitWindow#close`, removed `set(DONE)`: the state stays `INTERRUPTED`. Every
  later reader (`fire()` and `disarm()` CAS from `WAITING`, `close()` CAS from `WAITING` and its
  spin on `INTERRUPTING`) treats `INTERRUPTED` exactly like `DONE`.
- `CancellationToken#commitAncestorCancellation`, the final `state() == PROPAGATED_CANCELLED`
  negated, and replaced with `true`: the only caller, the deadline backstop in `Checkpoints`, uses
  the result only to decide whether to call `timeoutCancel()`, and returns `true` either way. After
  the transition attempt the token is no longer `RUNNING` in every interleaving (this call won, or
  another transition had committed), so `timeoutCancel()`'s `transitionTo(TIMEOUT)` fails and does
  nothing.

### `SURVIVED`: accepted residual limitation

- `Checkpoints$Wait#ended`, `System.nanoTime() - callerDeadline >= 0` changed to `> 0` (the caller's
  own limit). The mutant differs only when the clock reading equals the limit exactly: the original
  ends the wait, and the mutant takes one more zero-length wait. If the awaited event or a
  cancellation arrives between the two, the results differ, so the mutant is not equivalent. For
  example, a timed `checkAwait` on a latch counted down in that gap returns `false` originally and
  `true` under the mutant. No test can force the equal reading, because caller timeouts are measured
  on `System.nanoTime()` with no seam. The original matches the JDK's timed waits, which treat zero
  remaining time as elapsed. Impact: a one-tick timing boundary of a caller's own timeout, with no
  effect on deadlines (read on the scope's clock) or attribution. The maintainer accepted it as a
  residual nonblocking limitation on 2026-12-03, rejecting a caller-clock seam in `Checkpoints` as
  test-only API for a one-tick boundary.

### `SURVIVED`: unreachable through supported paths

- `ExecutionPhaseHintFuture#create(Callable, ExecutionRecord)`, the `() -> false` abort supplier
  replaced with `true`: every production execution future is created by `TaskSubmissions.prepare`
  through the three-argument factory, which passes the execution's own abort flag. The
  two-argument factory is called only by tests.

## Dispositions: mutants on unchanged lines

Every other `SURVIVED`, `NO_COVERAGE`, and `TIMED_OUT` entry (26) is on a line this change did not
modify, checked against `git diff -U0` of the base `fd4157ae`. Each matches a non-`KILLED` entry, by
class, method, mutator, and description, in the earlier audits under `verification/pit-audit/`:

- `ExecutionPhaseHintFuture`: `claimExecution` (true return), `claimSubmissionFailure`
  (`publishSkipped` removal), `run` (`parkNanos` and `SubmissionScope::restore` removals; three
  same-line `AtomicReference::set` removals with no coverage). Dispositioned in the 2026-11-04 and
  2026-11-24 records.
- `Task#of` (`pinTermination` removal) and `TaskObservation#publishSkipped` (`Verify::verify` and
  `publish` removals). Dispositioned in the 2026-10-31 and 2026-11-24 records.
- `TaskGroup`: `abandonStartup`, `awaitExecutionExit`, `bindTokens`,
  `cancelGroupAndUnfinishedMembers`, `cancelPrepared`, `converge`, `memberAt`, `prepare`,
  `submitPrepared`. The maintainer accepted these as residual nonblocking limitations on
  2026-11-29 (2026-11-28 join-policy record).
- `TaskGroup#prepare`, negated `definition.combineSlot() == null` in the execution-exit slot count:
  `TIMED_OUT` here and `KILLED` in `focused-taskgroup` by
  `TaskGroupExecutionExitTest#emptyGroupReportsImmediateExecutionExit`, as in the 2026-11-28 record.
  Disposition: expected mutation-induced liveness failure.

Disposition: unchanged by this change, which neither adds nor removes their evidence.

## Review

Two independent reviewers (Kimi k3.1-pro and GPT-5.6-sol), different families from the implementer
(Claude), checked every disposition on a modified line against the source and the XML. Both approved
the liveness, unreachable, and count dispositions, and both rejected an earlier equivalence claim for
the `Checkpoints$Wait#ended` boundary mutant, which the maintainer then accepted as a residual
nonblocking limitation.

## Freshness

The runs used `6130a33c`. The branch was later rebased onto `dev/v0.6.0` at `9c8a7855`, which
changes only `.github/dependabot.yml` relative to the branch's base `fd4157ae`, and merged;
`6130a33c` landed as `dc6c02c4`, whose tree differs from it only in that file.
`git diff dc6c02c4 36dd24b9 -- core pom.xml .mvn scripts/run-pit-core.sh` is empty, so every PIT
input (production code, tests, helpers, the POM, JVM configuration, and the runner script) is
byte-identical to the run's, and the affected scope of the rebase is empty. Later commits add only
this record's evidence, the delivery ledger, and `verification/contract-tests/`, which no partition
targets.

## Status

`pass`. The `Checkpoints$Wait#ended` boundary mutant is an accepted residual limitation. Every
other mutant on a modified line is `KILLED`, an expected mutation-induced liveness failure with a
focused reproduction, a proven equivalent, or unreachable through supported paths. The
unchanged-line entries keep their earlier dispositions.
