# Frozen contract: `Par.raceK` (feat/race-k)

Run: 2026-12-01-race-k. Base `7c658d0a0a0af0008dcd1e24f542a068aca06ed8`, head
`476010f6630ed1202ae3f7dd9b8d5c2ec0493d8d`. Sources: `inputs/design/batch-race.md`,
`inputs/design/sliding-window-refill.md`, `inputs/design/task-graph.md`, the public Javadoc in
`inputs/api/`, `inputs/user-guide-race-k.md`, `inputs/changelog-unreleased.md`, and the
`MUST:` lines in `inputs/commit-messages.txt`. Implementation details are not contracts.

Notation: a race is `par.raceK(k, elements, function, options)` returning `BatchRaceResult<R>`
`r`. A *success* is a candidate whose `TaskTermination` is `SUCCESS` (a null return included).
A *miss* is a candidate that ends `FAILED` (user failure or `SUBMISSION_REJECTED`) or `CANCELLED`
independently of the race's own decision.

## Arguments and admission

**C-001 Argument validation.** MUST throw `IllegalArgumentException` when `elements` is null or
empty, when `k < 1` or `k > elements.size()`, or when `options.joinPolicy()` is
`JoinPolicy.AWAIT_ALL`. MUST throw `NullPointerException` when `function` or `options` is null,
or the input contains a null element. In every case `function` MUST NOT run, and a `cancelOn`
source MUST NOT be left subscribed. Evidence: `Par.raceK` Javadoc, batch-race.md Arguments.
Uncertainty: the order of checks when several are violated at once is unspecified.

**C-002 Inherited timeout.** With `BatchOptions.inheritTimeout(..)` and no enclosing scoped task,
`raceK` MUST throw `IllegalArgumentException` before running any candidate. Evidence: Javadoc.

**C-003 Closed runtime.** After the owning `ParRuntime` is closed, `raceK` MUST throw
`IllegalStateException` without running any candidate. Evidence: Javadoc.

**C-004 Parallelism.** `BatchOptions.parallelism(p)` limits how many candidates run at once, not
how many win; `p < k` MUST be accepted and the race MAY still win. At no moment may more than `p`
candidates of one race run concurrently. Evidence: batch-race.md, sliding-window-refill.md.

## The decision

**C-010 Win.** When the race accepts its `k`th success, `r.termination().kind()` MUST be
`SUCCESS` and `r.termination().successful()` MUST be true, even when other candidates failed or
were cancelled. `r.winnerIndices()` MUST contain exactly `k` distinct input positions, each of
which has a `SUCCESS` result in `r.results()`. `r.winnerValuesOrThrow()` MUST return exactly `k`
values aligned with `winnerIndices()` (null values allowed).

**C-011 Counting.** `k` counts positions: equal values, repeated equal inputs, and null returns
each count as one success. Evidence: batch-race.md Arguments.

**C-012 Tolerated misses.** While `accepted successes + undecided candidates >= k`, a miss MUST NOT
end the race. Example: `k = 2` over three candidates where one fails fast and two succeed is a
win.

**C-013 Unwinnable.** The miss that makes `successes + undecided < k` MUST end the race at once,
without waiting for still-running candidates. The termination MUST be that miss's own
termination: `FAILED` with its `FailureCause` (the same throwable by identity for a user failure,
`SUBMISSION_REJECTED` for a rejection), or `CANCELLED` with its reason. `winnerValuesOrThrow()`
MUST throw the deciding failure as-is when unchecked, wrapped in `CompletionException` when
checked, and a `CancellationException` when the deciding termination is a cancellation.
Uncertainty: which miss decides when two misses settle concurrently.

**C-014 External stop.** When the batch deadline, a `cancelOn` source, or an enclosing scope's
cancellation stops the race before it is decided, `r.termination()` MUST be `CANCELLED` with that
source's reason (`DEADLINE_EXCEEDED`, `CANCELLED_BY_CALLER`, or the enclosing scope's attribution,
`DEADLINE_EXCEEDED` when that scope timed out). `winnerValuesOrThrow()` MUST throw
`CancellationException`. `winnerIndices()` lists the successes accepted before the stop, possibly
none. An interrupt of the thread calling `raceK` is not such a source.

**C-015 One frozen decision.** Exactly one of C-010, C-013, C-014 applies. Once `raceK` returns,
no later event (a late success, a loser's late exit) changes `r`: repeated reads of
`termination()`, `winnerIndices()`, `results()` return equal values.

**C-016 Results.** `r.results()` MUST hold one terminal result per input, in input order. A
candidate that settled before the race's cancellation reached it keeps its own result, even a
second success beyond `k`; filtering successes is therefore not a way to find the winners.

## Losers and cancellation

**C-020 Loser attribution after a win.** Every candidate that had not settled when the race was
won MUST read `CANCELLED` with `CancellationReason.Kind.QUORUM_REACHED`. A running loser MUST be
interrupted. A loser not yet handed to the executor MUST NOT run `function`.

**C-021 Loser attribution after an unwinnable race.** Candidates still unsettled when C-013
decides MUST read `CANCELLED` with `ABORTED_BY_FAIL_FAST` and be interrupted when running.

**C-022 No further handoff.** Once the race is decided, no further candidate MAY be handed to the
executor. An executor that would reject any further handoff MUST NOT cause a loser to read
`SUBMISSION_REJECTED`. Evidence: sliding-window-refill.md MUST list, commit `MUST:` lines.

**C-023 Nested scopes.** A batch, race, or group started inside a losing candidate MUST observe
its parent's cancellation: its unfinished work reads `CANCELLED_BY_PARENT_SCOPE`, including when
it runs inline on the loser's thread through a direct executor.

**C-024 Late deadline.** A batch deadline that expires after the race was won MUST NOT change the
race's `SUCCESS` termination or the losers' `QUORUM_REACHED` attribution.

**C-025 Interrupt-ignoring losers.** All results MUST be terminal when `raceK` returns. A loser that
ignores interruption MAY still be running: then `r.executionExitConfirmed()` MUST be false and
`r.unexitedExecutions()` MUST name the batch. With `closeGrace(Duration.ZERO)` the call MUST NOT
wait for physical exit. After the loser exits, `ParRuntime.awaitQuiescence` (after `close()`)
MUST be able to return true.

**C-026 Scope boundaries.** A won race MUST NOT cancel the caller's `cancelOn` source, the
enclosing scope, unrelated scopes, or the executor.

## Integration

**C-030 Executor wait graph.** A `raceK` call made inside a task execution MUST be recorded as an
admission in `ParRuntime.executorWaitReport()`, like `map`: a nested race on the caller's own
starvation-prone pool forms a self-loop cycle. Evidence: task-graph.md admission points,
`ExecutorWaitReport` and `ParRuntime` Javadoc.

**C-031 Unchanged neighbours.** `map`, `mapAndCombine`, and group `runAll` keep their outcomes:
under fail-fast a failure still cancels siblings with `ABORTED_BY_FAIL_FAST` and the scope reads
`FAILED`; `AWAIT_ALL` still runs every element.

**C-032 Public vocabulary.** `CancellationReason.Kind.QUORUM_REACHED` and
`CancellationReason.quorumReached(String)` exist; `quorumReached(source).kind()` is
`QUORUM_REACHED` and `source()` returns the given source.
