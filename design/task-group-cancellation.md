# TaskGroup Design Contract: Cancellation, Deadlines, and Attribution

> This document constrains TaskGroup cancellation, deadlines, and attribution. These mechanisms
> are entirely internal: the public surface exposes neither tokens nor running handles.

## 8. Cancellation, deadlines, and fail-fast

### 8.1 Token structure <a id="token-structure"></a>

Deadline, fail-fast, ancestor cancellation and the
[`GroupStart.cancelOn` request](cancellation-propagation.md#explicit-request-cancellation-inputs)
all use this [internal token](cancellation-propagation.md#token-kernel-type) tree.
There is no public group token, run handle or direct member cancellation entry.

```text
outer task token (nullable)
└─ group token
   ├─ member A token
   ├─ member B token
   └─ member C token
```

Propagation runs downward only: an outer task's cancellation reaches the group and its members,
and nothing the group or a member does cancels the outer token. A failure inside the group
reaches the outer task only as that member's or the group's result.

### 8.2 Direct member cancellation <a id="direct-member-cancellation"></a>

A direct cancellation of a member future or token is a package-private path. When
`memberCompleted` classifies the member as `CANCELLED_BY_CALLER`, it applies the
[join policy](cancellation-propagation.md#join-policy). For a fail-fast cascade it cancels the
group token **first**, then every still-unfinished member token. Siblings cancelled through
that group decision read `CANCELLED_BY_PARENT_SCOPE`. Already settled tasks keep their
termination. The [execution claim](task-termination-and-scope.md#execution-claim) decides
whether task code may run. An interrupt request after the claim cannot guarantee prompt exit.

### 8.3 Fail-fast

A member failure (user code or submission rejection) reaches the
[bound arbiter](cancellation-propagation.md#bind-protocol). Siblings cancelled by a winning
`FAIL_FAST` read `ABORTED_BY_FAIL_FAST`, distinct from direct cancellation above. Under
either policy the group waits for every frozen task, including the combine, before publishing
`CLOSED` and the result. [Primary termination](task-termination-and-scope.md#scope-termination)
selects the failed task independently of which transition won.

### 8.4 Deadline <a id="group-deadline" data-invariant></a>

The group timeout starts at submission preparation. Chained declaration time is excluded.
Apply the [deadline arithmetic and scheduler rules](cancellation-propagation.md#deadline-clock-domain)
first to the group under its outer deadline, then to each member under the group deadline.
`inheritTimeout()` gives a member the group deadline. The group creates no scheduler.

Before submission, `start()` proceeds in order.

1. An empty group is `SUCCESS` immediately and registers neither timer nor request source.
2. Attach completion observers to all member and terminal futures so every cancellation
   triggered by bind is counted.
3. After successful preparation [register the request](cancellation-propagation.md#explicit-request-cancellation-inputs),
   then bind the group token once for all work. This arms at most one group timer. A
   pre-completed request or expiry at bind cancels the registered work before any callable
   runs. If expiry wins, those tasks read `DEADLINE_EXCEEDED`.
4. Every member and terminal token MUST register the TIMEOUT-escalation listener first, and only
   then decide by deadline whether to skip bind. The listener calls
   `groupToken.timeoutCancel()` synchronously after the member CAS commits and before
   cancellation actions run.
   **Only when `memberToken.deadlineNanos() < groupToken.deadlineNanos()`** (i.e. the member has
   its own tighter deadline than the group) is that member token bound to its own future.
   Members inheriting the group deadline skip bind: downward propagation is already wired by the
   parent listener at token construction (group → member `PROPAGATED_CANCELLED`), the member
   future's cancellation is covered by the group bind above, and a member bind would only arm
   one redundant timer for the same instant. A member that skips bind can still have TIMEOUT
   committed by the checkpoint backstop; omitting the duplicate timer MUST NOT also omit the
   escalation of that real event. Such a token does not observe COMPLETED through bind; its other
   cancellations are still attributed by parent propagation.

Escalation lets the group commit `TIMEOUT` before the member's cancellation can trigger
fail-fast. It cannot override a [winning source](cancellation-propagation.md#token-commit).
Historical source: `proposal:P0015`. The [P0020 decision](decision-log.md#execution-lifetime-and-diagnostics)
keeps clock passage alone separate from committed cancellation.

Nested submissions have non-unique terminal states but deterministic attribution: a nested batch
inside a member callable inherits the group deadline, gets bound itself, and arms its own timer,
racing the propagation cascade at the same instant; its terminal state may be `TIMEOUT` (its own
timer fired first) rather than necessarily `PROPAGATED_CANCELLED`. Both terminal states are
attributed `DEADLINE_EXCEEDED` through `originState()`. A nested batch's own timeout appears to the outer layer only as a member
result — whoever owns the deadline that fired reports `DEADLINE_EXCEEDED`.

### 8.4.1 The token → reason attribution mapping (single implementation) <a id="outcome-attribution-mapping" data-invariant></a>

`TaskGroup.memberCompleted` and [batch settlement](batch-settle-attribution.md#settle-attribution)
classify each task when its future settles. They MUST use the same package-private
`TokenOutcomes.cancellationReason(token, source, whenUncommitted)` mapping. The source
identifies the affected work. The [commit order](cancellation-propagation.md#token-commit)
makes the decision visible before the cascade reaches its future.

| token state | attributed `CancellationReason.Kind` |
|---|---|
| `TIMEOUT` | `DEADLINE_EXCEEDED` |
| `QUORUM_REACHED` | `QUORUM_REACHED` for [race candidates](batch-race.md#race-decision) |
| `FAIL_FAST` | `ABORTED_BY_FAIL_FAST` |
| `CANCELLED` | `CANCELLED_BY_PARENT_SCOPE` (after-the-fact view: the token as a whole was cancelled) |
| `PROPAGATED_CANCELLED` | `DEADLINE_EXCEEDED` when `originState()` is `TIMEOUT`, otherwise `CANCELLED_BY_PARENT_SCOPE` |
| `RUNNING`/`COMPLETED` (no framework path committed) | the caller-supplied `whenUncommitted` |

`originState()` follows `PROPAGATED_CANCELLED` links to the first non-propagated state.
This preserves timeout attribution across multiple ancestors.

For a group member, `TaskGroup.memberCancellation` checks the member's own `TIMEOUT`
first (`DEADLINE_EXCEEDED`), otherwise applying the table to the group token. A batch
element uses the batch token. The fallback depends on how the future settled.

- A cancelled future uses `CANCELLED_BY_CALLER` when no framework cancellation committed.
- An exceptional completion can beat the cascading `cancel(true)`. For
  `CancellationException` or `InterruptedException`, `TokenOutcomes.causedByCancellation`
  routes the failure through the table with a null fallback. Without a committed
  cancellation the original failure remains `FAILED(USER_CODE_FAILURE)`, even after the
  deadline has passed. A business `TimeoutException` alone never signals cancellation.
- [Resource aborts](interruption-contract.md#checkpoint-waits) have a separate rule for
  values and exceptions after the abort runs. Submission rejection retains its own cause.

[Public observations](task-termination-and-scope.md#single-attribution) use this frozen task
result. Only [scope selection](task-termination-and-scope.md#scope-termination) consults the
group token again at convergence.

### 8.5 close and execution exit <a id="close-and-execution-exit" data-invariant></a>

The contract requires package-private `close()` to guarantee member future completion.
There is a potential implementation gap when a concurrent canceller wins the token
transition and pauses before cascading to members. A repeated cancellation request
does not itself prove the cascade has finished. Close grace bounds the wait
for execution exit. It gives no guarantee of observation publication. The synchronous
`runAll()` path reuses the grace calculation in `finish()`.

- self-wait conditions are validated first: when the current thread is executing task code of a
  member of this group (including the terminal combine) — including nested inline calls on the
  current thread that have not yet returned — throw `IllegalStateException`; the guard follows
  the `structuralParent` chain and does not only look at the innermost current context; task
  code that needs to terminate its own group should throw a business exception and go through
  fail-fast (the public surface has no direct-cancel entry for the current group);
- if the convergence report is unfinished, request cancellation of the group token idempotently,
  even if ordinary members have settled and the terminal combine is still running;
  cancellation races the [execution claim](task-termination-and-scope.md#execution-claim) synchronously;
- after cancellation propagation returns, wait for all members (including the terminal combine)
  to exit execution within the **close grace** budget. Close grace is a cleanup budget: when
  configured explicitly (`GroupStart.closeGrace(Duration)`) it counts from the `close()` call
  and is unrelated to the execution deadline; when unconfigured it is derived from the effective
  deadline remaining at close time — a timeout-triggered close returns directly once the budget
  is exhausted, so members ignoring interruption hold `close()` at most until the deadline.
  With zero grace, `close()` only cancels and does not wait;
- grace exhausted while task code is still running: record the names of the unexited tasks at
  WARN level — a leak must be visible data, not silence; this is a normal return, not an error;
- wait interrupted: the cancellation effect is kept, the calling thread's interrupt flag is
  restored, and the method returns; if already interrupted on entry, the cancellation is
  completed first, the wait is skipped, and the flag is preserved; `close()` declares no new
  checked exception;
- if the convergence report is done, skip the cancellation request. An empty group
  or a group with no outstanding executions needs no wait. Even after `CLOSED`, each
  idempotent call can still wait for an execution that remains `CLAIMED`. Future
  completion MUST NOT discard the execution state or its wait signal;
- does not close the `ParRuntime` or any registered executor.

The [public synchronous return](synchronous-scope-exit.md#decision-and-boundaries) has its
own wait and cleanup rules. For internal waits, [execution records](task-termination-and-scope.md#execution-claim)
feed the [exit barrier](task-termination-and-scope.md#exit-wait) and
[runtime quiescence](task-group-lifecycle.md#runtime-quiescence).
