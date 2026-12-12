# Task preparation and stopped windows · PIT audit, 12 December 2026

The change reduces per-task capture and callback allocation and stops late completions from
revisiting an abandoned suffix. The risks are lost context, duplicate execution, a stranded
signal and lost failure attribution. The [final XML](2026-12-12-task-context/reports/final.xml.gz)
has **220 killed, 16 timed out, six survived and zero uncovered**. All 16 timeouts reproduced as
mutation-induced liveness failures. Two survivors need a forced schedule outside the ordinary
suite. One further case depends on a second error injected by an executor. The disposition
below distinguishes these limits from a detected regression.

## Scope and records

PIT 1.30.2 ran on JDK 25.0.2, Maven 3.9.15, with four workers, no history and all core tests
under the normal Lincheck exclusion. One partition covered all methods and nested classes of
`TaskSubmissions`, `ScopedCallable`, `TaskObservation` and `SlidingWindowSubmitter`. It included
`TaskExecutionContext`, `ExecutionPhaseHintFuture` and `ExecutionRecord` to exercise binding,
rejection, cancellation, execution exit and release across callers. Each target produced XML
entries. The [final command](2026-12-12-task-context/run-meta/final.txt) specifies the ten
mutators, including void call removal. The last two runs supplied timeout constant 20000 and
factor 2.0. The [monitor](2026-12-12-task-context/logs/final-monitor.log.gz) and
[console](2026-12-12-task-context/logs/final.log.gz) record actual worker behavior.

| Source, tests and configuration | Killed | Survived | Timed out | No coverage | Other |
| --- | ---: | ---: | ---: | ---: | ---: |
| [Initial](2026-12-12-task-context/reports/initial.xml.gz) · [run metadata](2026-12-12-task-context/run-meta/initial.txt) | 209 | 18 | 11 | 3 | 0 |
| [Expanded tests](2026-12-12-task-context/reports/expanded.xml.gz) · [run metadata](2026-12-12-task-context/run-meta/expanded.txt) | 219 | 10 | 12 | 0 | 0 |
| [Final](2026-12-12-task-context/reports/final.xml.gz) · [run metadata](2026-12-12-task-context/run-meta/final.txt) | 220 | 6 | 16 | 0 | 0 |

An earlier [transport failure](2026-12-12-task-context/logs/transport.log.gz) timed out on the
coverage socket and produced no XML. The [retry](2026-12-12-task-context/run-meta/initial.txt)
used the [same revision](2026-12-12-task-context/run-meta/transport.txt) in a fresh directory. The first two
completed runs precede a comment-only rebase. The [comparison](2026-12-12-task-context/run-meta/rebase.txt)
checks compiled equivalence at that boundary. The final run includes the later code and tests.

The [index](2026-12-12-task-context/run-meta/comparison.tsv) lists every exception in any run and
the additional mutation in the last run. Numbers below are zero-based XML positions, using the
**final** column unless specified. Match by class, method, descriptor, mutator, description and
instruction indices. The added store shifts the later instructions in `drain`. Each run's
command, console, monitor, XML and replay files are listed in the
[checksums](2026-12-12-task-context/SHA256SUMS). Console paths are normalized. XML is lossless.

## Effects of strengthened tests

- `ExecutionPhaseHintFuture` 15, 64, 66–68 and 32 now fail checks for parking during interrupt
  delivery, terminal publication after exceptional cleanup, inline submission policy restoration
  and an absent abort. The three previously uncovered finally paths all ran. PIT warned about
  similar inlined sites. Exact bytecode replays distinguished all three terminal writes.
- 26 and 194 lose a rejected observation when cancellation intervenes between claim and settlement.
  `TaskSubmissionsTest.aRejectionObservationSurvivesCancellationBetweenClaimAndSettlement`
  tests the original cause and zero timings.
- 114, 122–124 and 140 leave a refill signal pending, repeat tail work or release a slot late.
  `SlidingWindowSubmitterTest.aStoppedWindowReleasesTheTailWithoutRepeatedCleanup` distinguishes
  each. 157 changes the full initial window's internal void signal to a zero refill count.
  See [focused reversals](2026-12-12-task-context/logs/focused.log.gz).
- Removing the new exhausted-index store (99) changed two tail reads to eight with three held
  siblings on each of the three stop paths. The original checked-failure wrapper also called
  executor code via `toString()` during settlement. Both rejection paths failed before the fixed
  message was supplied. [Reverting each fix](2026-12-12-task-context/logs/verified-fixes.log.gz)
  reproduced the failures and restoring it passed.
- The initial phase timeouts 14, 45 and 49–51 inverted the interrupt wait or denied execution and
  left a reader waiting. Their [isolated runs](2026-12-12-task-context/logs/liveness.log.gz)
  precede a later raw kill. Test order affects which witness appears first. In particular,
  `claimExecution` 22 survived twice, then PIT reported a kill in `LateFailureLoggingTest`.
  Five isolated runs of that exact mutant passed the cited method. Do not credit a reliable
  kill. The mutation retains the record claim's side effects. In the supported single-run
  protocol a lost claim follows skip or cancellation. The callable has been cleared or the
  future is cancelled before the entry check, so user code still cannot start.
- The out-of-range guard (102, formerly 101) was killed, survived, then killed. The claim probe
  pauses the worker after its range check, lets cancellation exchange the cursor for the list
  size, then resumes it. Only the mutant reads index two of a two-element list.

## Final timeouts

The [current replay log](2026-12-12-task-context/logs/current.log.gz) includes the XML positions,
class hashes in the commands, passing controls before and after,
and two thread dumps for each process still running after six seconds. The
[replay sources](2026-12-12-task-context/run-meta/replay-sources.txt.gz) use PIT's Gregor engine
to emit the indexed class, place it first on the class path and launch individual JUnit methods.
Earlier [interleaving evidence](2026-12-12-task-context/logs/interleaving.log.gz) uses the
pre-fix bytecode. Use the current log for the final offsets.

| Final positions | Method and broken progress condition | Reproducing method in `SlidingWindowSubmitterTest` |
| --- | --- | --- |
| 90, 98 | `drain` retries with zero slots. The same thread must return to run the queued tasks. | `honorsBatchParallelism` |
| 92, 93 | `drain` skips an eligible range or free slot, then reacquires ownership forever. | `ioBatchReportsEveryInitialSubmissionRejection` |
| 91, 104, 109, 148, 153, 156, 161 | Inverting the ownership or index check, dropping a handoff, returning zero parallelism or omitting the first drain leaves no worker to settle a future. | `ioBatchReportsEveryInitialSubmissionRejection` |
| 110, 144–147 | Omitting rejection cleanup, skipping claims or skipping settlement leaves a rejected future pending. | `ioBatchReportsEveryInitialSubmissionRejection` |

The focused controls pass. Four mutants spin and twelve park with no remaining producer.
Independent review matched the final XML, emitted mutations, commands, thread dumps and process
monitor and accepted `EXPECTED_MUTATION_LIVENESS` for these 16 entries. The raw status remains
`TIMED_OUT` in each case.

## Final survivors

- **96 and 97, negated post-release checks in `RefillDriver.drain`.** Both are real lost wakeups.
  With two tasks and width one, a debugger suspends only the owner immediately before it clears
  the drain flag. The worker finishes task one, returns the slot and loses the busy gate.
  After worker exit the owner must recheck for work. Either mutant instead returns with task two
  and the signal pending, no queued work and no active worker. Both controls run both tasks.
  The isolated JDK debugger test detects the faults. Ordinary Maven tests cannot force this
  internal gap and the production loop has no extra test hook.
- **89, post-release range boundary in `drain`.** At equality there is no index to hand off.
  Under normal settlement an owner handling the final index either still holds the gate or has
  settled the signal on release. Another attempt cannot change the outcome. The slot probe
  corroborates this. The separate `edge` probe exposes a limit. An executor casts the handed-off
  runnable to a listenable future, adds a direct listener throwing an `Error`, then rejects the
  task. That second error interrupts rejection cleanup. With the original owner paused after
  releasing the gate, the control signal stays pending even though both tasks settled. The
  mutant instead reports success. This pre-existing behavior is outside the ordinary rejection
  proof. Do not generalize the equivalence to arbitrary executor-installed listeners.
- **111, removing initial `settleFailure`.** This path has already settled the suffix, records
  `initialFailure` and now closes the cursor under the gate. The caller returns an independent
  completed void signal. No listener or caller sees the driver's private signal. The fixed
  checked wrapper no longer invokes user formatting code. Original and changed classes pass
  both focused tests. Before that fix this removal could mask the formatter defect.
- **121, returning true after an out-of-range claim.** Only cancellation can exchange the cursor
  for the size between checking and incrementing it. It already owns settlement. The extra
  iteration sees an exhausted cursor, cannot hand off anything and loses the settlement CAS.
  The claim probe confirms the same two terminal tasks and one submission.
- **193, removing the non-null check in `TaskObservation.publishSkipped`.** Only
  `TaskSubmissions.prepare` attaches the observation used by a rejection. Its `forTask`
  construction uses the required identity of the prepared task. A group summary or a fallback
  observation cannot reach this path. The invalid input is unreachable.

**Disposition.** All XML entries have evidence. The focused schedule checks supplement the
ordinary tests. The residual coverage boundary and the executor-installed listener case need
maintainer review. The overall delivery gate remains blocked pending independent review on a
different model family.
