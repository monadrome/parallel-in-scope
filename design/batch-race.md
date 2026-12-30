# First k successes with `MappedBatch.raceK`

Landed from `proposal:P0040`.

## Purpose

A caller reading interchangeable replicas needs `k` successful replies.
`par.batch(options).map(elements, function).raceK(k)` gives the race responsibility for
the decision and cleanup. It accepts at most `k` successful input positions, stops
admitting work once decided, and requests interrupting cancellation of every unfinished
candidate. A won race is not a cancelled scope, and the call does not promise that interrupted
code has exited.

Using `runAll` with `cancelOn` to approximate a race can lose the winning value. If a mapper
fires the request signal on the `k`th success and cancellation wins before the mapper returns,
the cancelled mapper reports `CANCELLED_BY_PARENT_SCOPE`. When that request determines the
[scope outcome](cancellation-propagation.md#explicit-request-cancellation-inputs), the batch
reports `CANCELLED` with `CANCELLED_BY_CALLER` and `orThrow()` throws. Taking `k` values
after `runAll` waits for the stragglers and selects by input order.

## Arguments

- `k` counts successful **positions**. Equal values, repeated inputs, and successful nulls count
  independently; comparing values for agreement is the application's decision.
- For `n` input positions, `1 <= k <= n`. An invalid `k`, a null or empty collection, or
  `JoinPolicy.AWAIT_ALL` is rejected with `IllegalArgumentException` before any work is submitted
  or `cancelOn` is subscribed. The race decides when the batch ends, so a join policy has no
  meaning for it. A null element is rejected with `NullPointerException`, as in `runAll`.
  The [declaration rules](task-group-api-and-options.md#batch-declaration) distinguish
  errors that leave the mapped stage usable from those that require reading the inputs.
  The runtime MUST accept the admission before the race inspects the collection. For a
  nonempty input the initial size is an estimate. The copied positions determine whether
  the quorum is possible, even when the size changes during the copy.
- `parallelism` limits concurrent candidates. A race can collect winners across
  successive window refills, so `parallelism < k` is valid.

## The decision <a id="race-decision" data-invariant></a>

Each candidate contributes its [settle-time termination](batch-settle-attribution.md) once.
"First" is the order in which the race accepts those terminations, not input order, timestamps,
or exit-observation order. Concurrent successes can take the last slot in either order. One
decision freezes the winner positions and the [scope termination](task-termination-and-scope.md):

| While the race is open | Decision and effect |
|---|---|
| A candidate succeeds | Append its position. On the `k`th success, commit `QUORUM_REACHED` on the batch token and cancel unfinished candidates; they read `CancellationReason.Kind.QUORUM_REACHED`. The scope termination is `SUCCESS`. |
| A candidate fails, is rejected, or is cancelled independently | Record the miss and continue while `accepted successes + undecided positions >= k`. The miss that makes that sum smaller than `k` decides: the token commits `FAIL_FAST` and cancels the rest (`ABORTED_BY_FAIL_FAST`). The scope termination is that miss's own termination: `FAILED` with its `FailureCause`, or `CANCELLED` with its reason. |
| The effective deadline, parent scope, or `cancelOn` commits first | The scope is `CANCELLED` with that source's attribution; the cascade's cancellations are not independent misses. An interrupt of the waiting caller is not such a source. |

The token's first-wins transition is the single decision point. The race publishes its winner
prefix (or deciding miss) before it completes, and the token commits its state before it
cancels, so every loser is attributed from the committed state. A `k`th success that loses the
transition to a deadline leaves a `CANCELLED` race whose `winnerIndices()` still holds the `k`
accepted positions. Conversely, once the token has committed cancellation, a
success that settles later MUST NOT enter the prefix, even when a checkpoint
confirmed expiry and the alarm has yet to run. An in-flight acceptance that
already read a running token can still validate that read if its tally snapshot
remains current. Closing the tally invalidates such a pending update. Its individual result still follows the normal
[settlement rules](batch-settle-attribution.md).

No later event changes the decision. `winnerIndices()` lists the accepted positions in
acceptance order, including on an unsuccessful race; `winnerValuesOrThrow()` returns exactly
`k` values on success and otherwise throws the deciding failure (unchecked as-is, checked in
`CompletionException`) or a `CancellationException`. `results()` keeps every input's real
termination in input order. A non-winner that settles before cancellation reaches it keeps that
result, even another success, so filtering the successes need not recover the winners. A handoff
failure keeps the [window's shared rejection](sliding-window-refill.md) for the unsubmitted
suffix; candidates already handed off may still supply enough successes. A rejection that
decides the race keeps the batch shape: its `FailureCause.Kind` is `SUBMISSION_REJECTED`, and its
throwable is a `SubmissionException` whose cause is the executor's `RejectedExecutionException`.

## Mechanism <a id="mechanism"></a>

The race reuses the prepared batch views, [token binding](cancellation-propagation.md), the
refill driver, and [synchronous exit](synchronous-scope-exit.md). Like `runAll`, a nested race is an
admission point of the [executor dependency graph](task-graph.md#admission-points).

- **Bind.** `QuorumRace.bindRace` installs the race as the business outcome in place
  of `allAsList`/`successfulAsList`. The race subscribes to every view's pinned settle
  termination before the first handoff, including an inline one. The bind installs the token
  commit on the race before submission, and the deadline and `cancelOn` share the same
  first-wins transition. The deciding thread commits the token before completing
  the race and cancelling the candidates and submission signal. Apply
  [staged propagation](cancellation-propagation.md#token-commit) so a nested
  scope running inline in a loser sees cancellation before that thread is
  interrupted. The race needs no polling, extra waiting thread or listener
  attached after submission. When the budget expires before binding, the token
  cancels work without connecting the race. Bind MUST then close the race
  directly. Those cancelled candidates are no longer independent misses and
  cannot complete the race for the waiting caller.
- **Window.** The refill driver claims nothing once the token has committed, so cancelling a
  running loser, whose completion runs a refill, cannot hand an unclaimed element to the
  executor ([sliding-window refill](sliding-window-refill.md)).
- **Acceptance.** Each attempt reads the tally, checks that the batch token is
  still running, then conditionally updates that same tally. A successful update
  validates the snapshot at the token read. If another candidate or the closing
  thread changed the tally, retry from a fresh snapshot. This keeps an accepted
  position when its token commit loses, but excludes candidates that arrive after
  a checkpoint has already confirmed cancellation.
- **Cancellation.** The race closes its tally before cancelling candidates.
  Closing invalidates an in-flight attempt that already read a running token. Even if a competing decision has already
  completed the token future, cancellation must reach the outstanding work.
  After losing a transition, the deciding thread may cancel outstanding work
  once the broadcaster has notified all live aborts. Before then it MUST leave
  cancellation to the broadcaster. A deadline action
  that loses to quorum or a deciding miss MUST leave delivery to the deciding
  thread. If a checkpoint confirmed timeout first, the timer still owes delivery.
  Every cancellation path includes the submission signal. If a nested worker
  refuses interruption, the deciding thread MUST still publish the race and
  then cancel the losers before reporting the error. Publishing in a
  `finally` block alone would leave the losers running indefinitely.
- **Scope termination.** The all-success derivation of an ordinary batch would read the
  cancelled losers as a cancelled scope. `TaskBatch.awaitRace` waits for the race to complete,
  then derives the race's termination from the committed token state and the race's deciding
  miss. The wait is needed because an element's settle pin can release the freezing thread
  before the race listener on that pin has run; once every element has settled, the race is
  already decided or about to be.

On a win the token both projects success for the scope and stops unfinished work. The existing
`cancel(true)` reaches prepared futures, and the token state propagates to checkpoints and
nested scopes, since cancelling futures alone misses nested waits. A nested scope still open
inside a loser reads `CANCELLED_BY_PARENT_SCOPE`, not a win of its own. The window claims no
fresh element after the commit. A position whose
execution claim loses to cancellation never enters the function and is not reported as
rejected; a handoff already in flight still races its own execution claim. The inherited
deadline ceiling and the waiting caller's interrupt flag behave as for `runAll`, and the caller's
source, parent, unrelated scopes, and executor are not cancelled.

Apply the [synchronous freeze](synchronous-scope-exit.md#decision-and-boundaries) to
losers as well as winners. A win cannot kill a thread, purge the queue, roll back external
effects or bound a non-cooperating execution on the caller's own thread.

## Verification

The quorum tests cover a tolerated miss, the cause of a deciding miss, rejected handoffs as
misses, successful nulls when `k = n`, exactly `k` distinct winners under contention, and invalid
arguments. They check that the `k`th success interrupts a running loser, an impossible quorum
interrupts blocked candidates, and an interrupt-ignoring loser can outlive a zero-grace return.

The ordering tests hold cancellation between token commitment and delivery to task futures.
They check that the initial window and refills both stop claiming work at the next handoff
check. Other tests cover unclaimed candidates after a win or deciding miss, a pre-cancelled
source, nested-scope attribution (including inline execution), and `cancelOn` and deadline
decisions. They force a freeze before a decision, a late success after cancellation, a decision
during unfinished cancellation, and a late deadline on either side of race completion.
Plain batches, combined batches and groups retain separate bind-outcome tests.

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
