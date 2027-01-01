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

An outer task's cancellation propagates down to the group and its members.
Inner failures and independent timeouts reach the outer task only as results.
A checkpoint discovering [shared expiry](cancellation-propagation.md#token-commit)
can confirm it for the whole path.

### 8.2 Direct member cancellation <a id="direct-member-cancellation"></a>

A caller can cancel an adopted source directly. The underlying member future can
also be cancelled within the kernel. When `memberCompleted` classifies a member
as `CANCELLED_BY_CALLER`, the [join policy](cancellation-propagation.md#join-policy)
applies to that direct result. Under `AWAIT_ALL` siblings continue. Under `FAIL_FAST`
the group first attempts `CANCELLED`. If it wins, it propagates cancellation to
unfinished siblings, which read `CANCELLED_BY_PARENT_SCOPE`. If it loses, it
MUST leave sibling propagation to the winner. For example, a checkpoint can
confirm the group's timeout between classifying a direct member and trying
to cancel the group. Cancelling sibling tokens individually would give their
nested calls a different origin. The group reports
`CANCELLED_BY_MEMBER` subject to [primary selection](task-termination-and-scope.md#scope-termination).
Already settled tasks keep their termination. The [execution claim](task-termination-and-scope.md#execution-claim)
decides whether task code may run. An interrupt request after the claim cannot
guarantee prompt exit.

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
   then bind the group once for all work. A pre-completed request or expiry at bind
   cancels that work before any callable runs. Tasks cancelled by expiry read
   `DEADLINE_EXCEEDED`.
4. A member or terminal combine MUST register separately if its effective
   cutoff is **strictly earlier** than the group's. All other members MUST
   use group coverage. If one observes shared expiry first, it follows the
   [path through the group](cancellation-propagation.md#token-commit).

The tighter member owns its registration. Once it has classified a value,
failure or cancellation, the group MUST retire that member's deadline before
counting a success or applying the join policy. The member token's
`COMPLETED` records the end of its budget. The frozen result still determines
success or failure. Waiting for the singleton join leaves the alarm live
while an inline combine runs or while an `AWAIT_ALL` sibling can still succeed.
Using the same token transition lets an earlier timeout stand even if its
timer is still reporting it.

Retirement detaches the registration before cancelling the timer handle.
If cancellation of the handle throws after completion won, report the cleanup
failure through the listener failure path and still process the outcome. Letting
the failure escape here can strand a declared combine. Cancellation delivery
keeps its own error reporting rules.

A delayed notification MUST NOT use that member to time out the group. If the
member commits `TIMEOUT` first, it reports the timeout to its group under either
join policy. The group commits `TIMEOUT` if still running and propagates to
siblings. A prior group decision stands. Its longer deadline remains unchanged.

Before the member or a descendant responds to this timeout, the group MUST have
accepted it or reached a competing decision. Another observer finding the
member timed out with the reporting thread paused must complete that check
itself. A listener on the member alone leaves a gap in which its acknowledgement
can trigger fail-fast.

The timer can pause after recording the member timeout and before reporting it
to the group. After classifying the member locally, the completion observer
MUST report that timeout before counting a success or applying the join policy.
This keeps a normal return as the member's value while preventing an inline
combine from entering user code under a group that missed the timeout. A
business failure keeps its cause. Waiting for the timer would block the
completion observer, and relying on the later join callback would let the
group commit a different decision first. Escalation came from `proposal:P0015`.

A shorter deadline on a **nested scope** inside the member belongs to that
scope. The member may handle its result and continue. The group applies its
policy only to the direct member's outcome. Parent cancellation still reaches
a running nested scope even when it has a shorter deadline.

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

**Settlement is local.** A batch reads its own token. A group checks for a
direct member's own `TIMEOUT` first, then uses the group token. Classification
MUST NOT search for pending ancestor cancellations, read the clock, commit a
missing decision or deliver cancellation. For an already accepted
`PROPAGATED_CANCELLED`, `originState()` can follow the confirmed links to the
first non-propagated state. This preserves timeout attribution across levels.

Suppose one branch uses an application future to pass a checkpoint exception
to a sibling in another nested group. If that group and its member have yet to
accept cancellation, the exception is a user failure there and can trigger
`FAIL_FAST`. Consulting a common ancestor would turn the same task outcome into
a cancellation solely because a different branch observed a timeout.

A cancelled future uses `CANCELLED_BY_CALLER` absent local cancellation.
If the task outcome settles first, use the following rules **when local
cancellation has committed**. [Abort start](interruption-contract.md#checkpoint-waits)
is specific to this execution.

| Task outcome | No abort started | Abort started |
|---|---|---|
| Value, including `null` | Success | Cancellation |
| `CancellationException` or `InterruptedException` | Cancellation | Cancellation |
| Other business `Exception`, including `TimeoutException` | Failure | Cancellation |
| Business `Error` | Failure | Failure |

Absent local cancellation, a thrown exception remains a user failure even
after the cutoff. Keep the original cause on failures and the committed reason
on cancellations. [Submission rejection](task-group-submission.md#prepared-submission)
keeps its own attribution. If future cancellation won, a later value or throwable
cannot replace it.

[Public observations](task-termination-and-scope.md#single-attribution) use this frozen task
result. Only [scope selection](task-termination-and-scope.md#scope-termination) consults the
group token again at convergence.

### 8.5 close and execution exit <a id="close-and-execution-exit" data-invariant></a>

The contract requires package-private `close()` to guarantee member future completion.
A checkpoint can confirm expiry without notifying siblings. In that case the
[closing scope](cancellation-propagation.md#token-commit) claims pending delivery
before waiting for execution exit. Even after the report is ready, a member
may have left a nested batch waiting for that notification. Close MUST attempt
the pending delivery then too. Closing a successful group MUST NOT start a new
cancellation of its descendants. A concurrent broadcaster
that has already claimed delivery keeps it. Close MUST NOT repeat listeners
or wait on the broadcaster's user callbacks. There is still a potential gap
if that broadcaster pauses before cascading to members. A repeated request
alone cannot prove the cascade has finished.

Close grace bounds the wait for execution exit. It gives no guarantee of
observation publication. The synchronous `runAll()` path reuses the grace
calculation in `finish()`.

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

For both internal group and batch handles, rejecting a self-wait leaves the
bindings in force. Once that guard passes, a cancellation failure still
allows the bounded wait. Close MUST revoke the bindings selected for
revocation even if cancellation or the wait throws. When both fail,
close rethrows the original cancellation failure and requests a
[separate diagnostic](task-group-api-and-options.md#logging) for the wait failure.

The [public synchronous return](synchronous-scope-exit.md#decision-and-boundaries) has its
own wait and cleanup rules. For internal waits, [execution records](task-termination-and-scope.md#execution-claim)
feed the [exit barrier](task-termination-and-scope.md#exit-wait) and
[runtime quiescence](task-group-lifecycle.md#runtime-quiescence).
