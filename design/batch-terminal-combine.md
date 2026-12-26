# Batch Terminal Combine Contract

`par.batch(options).map(elements, function).combine(combinePar, combiner).runAll()`
executes a homogeneous batch and **one** all-success combine in the same scope.
The [batch declaration](task-group-api-and-options.md#batch-declaration) owns stage
transitions and validation. [Group combines](task-group-terminal-combine.md) have
their own member and value rules.

## Lifecycle invariants

`Par.PreparedBatch` owns element preparation and window startup for both forms of
batch `runAll` and for [races](batch-race.md#race-decision). Only a combined batch
prepares a terminal task. Its `PreparedCombine` owns the handoff after the elements
settle. Reusing a completed plain batch would close the budget before assembly and leave
the terminal outside the cancellation set.

- MUST: the combine task is prepared in the same admission as all elements (token,
  TaskExecutionContext, and TTL capture all complete on the calling thread), and bound before
  submission; no lazy preparation.
- MUST: the combine view wraps the real prepared future from creation and joins the batch
  token's bind set; the batch token MUST NOT commit COMPLETED before the combine is terminal, and
  the fail-fast/deadline cascade MUST be able to reach an unsubmitted combine.
- MUST: the combine is submitted exactly once after all elements succeed (three layers: a
  one-shot latch + a future terminality check + a phase claim), and is submitted to combinePar
  only at that moment; when any element fails, is cancelled, or the deadline expires first, the
  combine does not run and goes terminal as cancelled (following batch attribution), and a
  submission rejection is FAILED(SUBMISSION_REJECTED). The
  [join policy](cancellation-propagation.md#join-policy) determines when to cancel a
  skipped combine under `AWAIT_ALL`.
- MUST: both join policies decide eligibility and read values from the same
  [pinned element outcomes](batch-settle-attribution.md#settle-attribution).
  A future may return truncated data after an abort. Register the wakeup on the
  element views after bind, before submission. For successful mappers, the prepared
  future publishes its pin and notifies the bind listener before this wakeup. Running
  the combine inline inside pin publication would delay the last bind notification
  and let a late cancellation undo success. Including the terminal would make it
  wait for itself. A cancellation
  already visible on the batch token prevents handoff even before it reaches the child.
- MUST: the combiner is a `Combiner<List<@Nullable E>, C>`, receiving element success values in
  input order; successful null elements appear as null entries, and element-level nullability
  must be written on the signature (JSpecify-aware users check for null accordingly); checked
  exceptions record FAILED(USER_CODE_FAILURE) with the original cause kept.
- MUST: the combine has its own MultiTaskContext (a structural child node of the batch unit, a
  cancellation child token). At [admission](task-graph.md#admission-points), the graph
  MUST record the nested caller's dependencies on the selected batch and combine executors
  together, even if the combine is skipped. Selecting the caller's executor creates a self-loop.
  The graph MUST NOT infer a batch → combine edge from data flow or fabricate group
  memberships or arbitrary DAGs. The combine's child token gets no independent bind — its
  deadline and cascade are carried by the batch token, from the same source as the rule for
  group members whose deadline equals the group's skipping bind. For the same reason, a
  `TIMEOUT` the combine's token commits itself (a checkpoint reaching the shared deadline before
  the batch timer) MUST escalate to the batch token, as a group member's does
  ([group deadline](task-group-cancellation.md#group-deadline)); otherwise the combine's
  acknowledgement settles as a user failure.
  For example, if mapping consumes 80 ms of a 100 ms budget, the combine starts
  with 20 ms left. Time spent queued for the combine also counts against that budget.
- MUST: the sliding-window cap, closeGrace bounded cleanup, and execution-exit tracking cover
  both elements and the combine (tracker slots N+1); the frozen result keeps the elements'
  `TaskBatchResult`, the combine's `ImmediateResult`, the combine's terminal observation, and
  the unexited-execution diagnostics together.
- The combine MUST NOT run on an empty batch. Zero elements have no fan-out to
  combine. `CombinedBatch.runAll` rejects empty input even when the declaration
  originally referenced a nonempty collection.
- `combine` MUST NOT accept a `Par` from a different runtime. The caller may correct
  this declaration before `runAll`.

## Submission and attribution <a id="combine-submission"></a>

- The thread that observes convergence submits the combine. Routing submission back
  through the waiting caller could delay it until an executor returns from handoff
  or occupy that caller in a direct combine during cancellation. Apply the same
  [inline guard](task-group-terminal-combine.md#combine-inline-guard) as for a
  group combine. When the guard applies, the combine body never runs.
  The inline guard cannot replace a cancellation that settled the future first.
  If the executor throws before execution starts, apply the separate
  [handoff failure rules](task-group-submission.md#prepared-submission).
  When the [settlement listener](batch-settle-attribution.md#settle-attribution)
  classifies the terminal result, a handoff failure it can already read takes
  precedence over cancellation of the underlying future. A later record cannot
  change the pinned result.
- A `TimeoutException` from the combine's business code is FAILED(USER_CODE_FAILURE), not a
  framework deadline (bind classifies by event source, see
  [cancellation-propagation.md](cancellation-propagation.md#bind-protocol)).
- A combine failure does not tamper with element results: element SUCCESS/failure attribution
  and observations are kept as-is.
- MUST: freeze the primary outcome once. Select the first failed element in input
  order, then a recorded terminal failure, ahead of cancellation. Returning a cancelled
  batch outcome first would hide a combine failure when a caller cancels during assembly.
  Keep successful element values readable independently.
- MUST apply the [aggregate read order](synchronous-scope-exit.md#public-results) to
  `terminalValueOrThrow()` and `orThrow()`. A skipped combine must never mask the element
  failure that triggered its cancellation.
