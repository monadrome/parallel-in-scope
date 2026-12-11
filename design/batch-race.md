# `Par.raceK`: first k successes, cancel the rest

Landed from `proposal:P0040`.

## Purpose

A caller reading interchangeable replicas needs `k` replies, not the first `k` attempts to
finish or an answer from every replica. `Par.raceK(k, elements, function, options)` makes the
race own the decision and cleanup. It accepts at most `k` successful input positions and
requests interrupting cancellation of every unfinished candidate. Refills observing the decision
stop additional handoffs. A won race is not a cancelled scope, and the call does not promise that interrupted
code has exited.

Without it, `map` with `cancelOn` approximates an early stop through shared state, and the
approximation is wrong: the mapper that fires the signal on the `k`th success has its own future
cancelled before it returns, so that winner is recorded as `CANCELLED_BY_CALLER`, the scope reads
`CANCELLED`, and `orThrow()` throws on a won race. Taking `k` values after `map` avoids the side
channel but waits for the stragglers and selects by input order.

## Arguments

- `k` counts successful **positions**. Equal values, repeated inputs, and successful nulls count
  independently; comparing values for agreement is the application's decision.
- For `n` input positions, `1 <= k <= n`. An invalid `k`, a null or empty collection, or
  `JoinPolicy.AWAIT_ALL` is rejected with `IllegalArgumentException` before any work is submitted
  or `cancelOn` is subscribed. The race decides when the batch ends, so a join policy has no
  meaning for it. A null element is rejected with `NullPointerException`, as in `map`.
- `BatchOptions.parallelism` limits concurrent candidates, not winners: `parallelism < k` is
  valid.

## The decision

Each candidate contributes its [settle-time termination](batch-settle-attribution.md) once.
"First" is the order in which the race accepts those terminations, not input order, timestamps,
or exit-observation order. Concurrent successes can take the last slot in either order. One
decision freezes the winner positions and the [scope termination](task-termination-and-scope.md):

| While the race is open | Decision and effect |
|---|---|
| A candidate succeeds | Append its position. On the `k`th success, commit `QUORUM_REACHED` on the batch token and request cancellation of unfinished candidates. Candidates cancelled by the race read `CancellationReason.Kind.QUORUM_REACHED`. The scope termination is `SUCCESS`. |
| A candidate fails, is rejected, or is cancelled independently | Record the miss and continue while `accepted successes + undecided positions >= k`. The miss that makes that sum smaller than `k` decides: the token commits `FAIL_FAST` and cancels the rest (`ABORTED_BY_FAIL_FAST`). The scope termination is that miss's own termination: `FAILED` with its `FailureCause`, or `CANCELLED` with its reason. |
| The effective deadline, parent scope, or `cancelOn` commits first | The scope is `CANCELLED` with that source's attribution; the cascade's cancellations are not independent misses. An interrupt of the waiting caller is not such a source. |

The token's first-wins transition is the single decision point. The race publishes its winner
prefix (or deciding miss) before it completes, and the token commits its state before it
cancels, so candidates cancelled by that cascade are attributed from the committed state. A `k`th success that loses the
transition to a deadline leaves a `CANCELLED` race whose `winnerIndices()` still holds the `k`
accepted positions.

No later event changes the decision. `winnerIndices()` lists the accepted positions in
acceptance order, including on an unsuccessful race; `winnerValuesOrThrow()` returns exactly
`k` values on success and otherwise throws the deciding failure (unchecked as-is, checked in
`CompletionException`) or a `CancellationException`. `results()` keeps every input's real
termination in input order. A non-winner that settles before cancellation reaches it keeps that
result, even another success, so filtering the successes need not recover the winners. A handoff
failure attempts the [window's shared rejection](sliding-window-refill.md) for the unsubmitted
suffix. A candidate whose phase was already claimed by execution or cancellation follows
that winning path; candidates already handed off may still supply enough successes. A rejection that
decides the race keeps the batch shape: its `FailureCause.Kind` is `SUBMISSION_REJECTED`, and its
throwable is a `SubmissionException` whose cause is the executor's `RejectedExecutionException`.

## Mechanism

The race reuses the prepared batch views, [token binding](cancellation-propagation.md), the
refill driver, and [synchronous exit](synchronous-scope-exit.md). Like `map`, a nested race is an
admission point of the [executor wait graph](task-graph.md#admission-points). Two boundaries change:

- **Bind.** `CancellationToken.bindRace` binds a `QuorumRace` as the business outcome in place
  of `allAsList`/`successfulAsList`. The race subscribes to every view's pinned settle
  termination before the first handoff, including an inline one. The bind installs the token
  commit on the race before submission, and the deadline and `cancelOn` share the same
  first-wins transition. The deciding thread runs three steps in order: it commits the token,
  completes the race (which completes the token's future and cancels child tokens), and only
  then cancels the candidates and the submission canceller. A completed race therefore implies
  a committed token, and a nested scope running inline in a loser reads its parent's
  cancellation before the loser's thread is interrupted. Nothing is attached after `map`,
  polled, or waited on by an extra thread.
- **Window.** A refill triggered by the cancellation cascade observes the committed token
  and stops before the executor handoff. An index can be reserved before that observation.
  Initial-window candidates and handoffs already past their check race cancellation through
  their prepared futures ([sliding-window refill](sliding-window-refill.md)).
- **Cancellation.** When an explicit or parent cancellation cancels the race, the race closes its
  tally before cancelling the candidates, so a success whose race listener runs late does not
  join the frozen `winnerIndices()`. A deciding race cancels its losers even when another
  transition committed first, because a cancellation held between its commit and its cascade
  would otherwise find the token future already completed. A deadline action that lost the
  transition never cancels for a race, since the winner of every transition already cancels the
  work, so it cannot interrupt a loser ahead of the child tokens; ordinary batches keep the
  losing deadline's cascade.
- **Scope termination.** The all-success derivation of an ordinary batch would read the
  cancelled losers as a cancelled scope. `TaskBatch.finishRace` waits for the race to complete,
  then derives the race's termination from the committed token state and the race's deciding
  miss. The wait is needed because an element's settle pin can release the freezing thread
  before the race listener on that pin has run; once every element has settled, the race is
  already decided or about to be.

On a win the token both projects success for the scope and stops unfinished work. The existing
`cancel(true)` reaches prepared futures, and the token state propagates to checkpoints and
nested scopes, since cancelling futures alone misses nested waits. A nested scope still open
inside a loser reads `CANCELLED_BY_PARENT_SCOPE`. A refill observing the commit stops before
its handoff, while index reservation can occur before that observation. A future cancelled
before claiming execution eligibility never enters the function. A handoff already in flight still races its own
execution claim. The inherited
deadline ceiling and the waiting caller's interrupt flag behave as for `map`, and the caller's
source, parent, unrelated scopes, and executor are not cancelled.

Every result is terminal on return. Physical exit is separate: one `closeGrace` budget covers
cleanup (the remaining deadline when unset), and `Duration.ZERO` does not wait for physical
exit. Callers inspect `executionExitConfirmed()` and `unexitedExecutions()` before releasing
shared resources. This is not a thread kill, queue purge, or rollback of an external side
effect, nor a hard return-time guarantee when a direct executor runs non-cooperating code on the
caller itself.

## Verification

`BatchRaceKTest` covers: the `k`th success interrupting a running loser; a tolerated miss; the
deciding miss's cause with cancellation-triggered refills stopped; impossibility interrupting blocked candidates;
exactly `k` distinct winners under contention; `k = n` with successful nulls; unclaimed
candidates never running after a win; nested-scope attribution; deadline and `cancelOn`
decisions; a pre-cancelled source running nothing; rejected handoffs as misses; an
interrupt-ignoring loser outliving a zero-grace return; refills observing the decision stop
admission; an inline nested scope reading parent cancellation; and argument rejection. `BatchRaceFreezeOrderTest`
gates the freeze-before-decision window, the late success after a cancellation, a decision
after an unfinished cancellation, and a late deadline before and after the race completes. Ordinary `map`,
`mapAndCombine`, and `runAll` keep their own bind outcomes and their existing tests.

## Boundaries and rejected alternatives

- **One `Par` and a homogeneous function**, inside the existing
  [Batch/Group boundary](task-group-api-and-options.md). A keyed race across heterogeneous group
  members or adopted futures needs different winner identities and ownership rules.
- **First *terminal* outcomes** were rejected: they let fast failures defeat healthy replicas.
- **First-k as a third `JoinPolicy`** was rejected (see
  [cancellation propagation](cancellation-propagation.md)): it returns `k` winners rather than
  input-aligned results, and `orThrow()` means "every element succeeded".
- **A public failure-policy switch, a "leave losers running" flag, and an asynchronous race
  handle** each return cleanup responsibility to the caller without helping this use case.
- **Delayed hedging** (start the next candidate only after a wait) is not expressed: every
  candidate is admitted through the window at once. Clients that hedge with their own timing
  keep that in the client.
