# Frozen contract: JoinPolicy and deterministic scope termination

Scope: the public behavior added or changed between `729cb8742acc529db16980e12e7433ea91fe1311`
and `9bbeee488fddde0706e8a17e64407ad1e82c4619` of `parallel-in-scope` (`core`). Sources:
`JoinPolicy`, `BatchOptions`, `GroupStart`, `TaskBatchResult`, `TaskGroupResult`,
`ScopeTermination`, `BatchCombinedResult`, and `CancellationReason` Javadoc; `docs/en/user-guide.md`
sections "Let every element finish" and "Scope termination"; `design/cancellation-propagation.md`
section 1.1; `design/task-termination-and-scope.md` section 4; `CHANGELOG.md` (Unreleased).

Terms. A *scope* is one `Par.map`, one `Par.mapAndCombine`, or one group run (`runAll`). A
*member* is a batch element or a group member (`par` or `adopt`); a combine is not a member. A
member *settles* when its result becomes terminal. *Declaration order* is the order of `par`/`adopt`
calls; *input order* is the order of the batch input collection. A *direct member cancellation* is
cancelling an adopted member's source future from outside the library after `runAll` started.

## C-1 Declaring the policy

- MUST: `BatchOptions.timeout(name, d).joinPolicy()` and `BatchOptions.inheritTimeout(name).joinPolicy()`
  return `JoinPolicy.FAIL_FAST`.
- MUST: `joinPolicy(p)` returns a copy whose `joinPolicy()` is `p`; every other wither
  (`parallelism`, `rejectEnqueue`, `closeGrace`, `cancelOn`) preserves the policy, and the
  original instance is unchanged.
- MUST: `BatchOptions.joinPolicy(null)` and `GroupStart.joinPolicy(null)` throw
  `NullPointerException`.
- MUST: `GroupStart.joinPolicy(p)` returns the same stage for chaining and is callable only before
  the first member: calling it on a `GroupStart` reference after a member was declared from it throws
  `IllegalStateException`; calling it from a thread other than the draft's creator throws
  `IllegalStateException`.
- MUST: a group that never calls `joinPolicy` behaves as `FAIL_FAST`.
- Evidence: `BatchOptions` and `GroupStart` Javadoc. Uncertainty: none.

## C-2 Batch under AWAIT_ALL: members run to completion

Precondition: `Par.map` with `joinPolicy(AWAIT_ALL)`, an explicit timeout long enough not to expire.

- MUST: an element whose function throws ends `FAILED` with a `USER_CODE_FAILURE` cause carrying
  that throwable; every other element still runs and keeps its own outcome (a returned value is
  `SUCCESS`).
- MUST: this holds even when the failing element settles before a sibling starts, including with
  `parallelism(1)`: elements not yet submitted by the sliding window are still submitted and run.
- MUST: `results()` has one entry per input element in input order.
- MUST: when any element failed, `termination().kind()` is `FAILED`, `termination().failure()` is
  the first failed element's throwable in input order, `failedTaskResult()` is that element's
  result, `orThrow()` and `valuesOrThrow()` throw that throwable as-is when it is unchecked (wrapped
  in `CompletionException` when checked).
- MUST: when every element succeeded, the result is the same as under `FAIL_FAST`.
- Evidence: `BatchOptions.joinPolicy` Javadoc, user guide "Let every element finish".

## C-3 Batch under AWAIT_ALL: cancellation sources still cancel

- MUST: a batch deadline that expires after some elements settled ends every unfinished element
  `CANCELLED` with `DEADLINE_EXCEEDED`; settled elements keep their outcomes; when an element had
  failed, the scope termination is `FAILED` with that failure and `orThrow()` throws it.
- MUST: a `cancelOn` source completing while elements run cancels every unfinished element (their
  running code is interrupted), and with no recorded failure the scope termination is `CANCELLED`
  with `CANCELLED_BY_CALLER`.
- MUST: when an enclosing `FAIL_FAST` scope is cancelled (for example a sibling of the enclosing
  element fails), an `AWAIT_ALL` batch nested in an enclosing element is cancelled: its unfinished
  elements end `CANCELLED` with `CANCELLED_BY_PARENT_SCOPE`.
- Evidence: `JoinPolicy`, `BatchOptions.joinPolicy` Javadoc; user guide.

## C-4 mapAndCombine under AWAIT_ALL

- MUST: when every element succeeded, the combiner runs exactly once with the element values in
  input order, and `terminalValueOrThrow()` returns its value; the scope termination is `SUCCESS`.
- MUST: when any element failed, every element still runs to its own outcome; the combiner never
  runs; `terminalResult()` is `CANCELLED` with `ABORTED_BY_FAIL_FAST`; `termination()` is `FAILED`
  with the first element failure in input order; `orThrow()` throws that element failure, not a
  cancellation; the call returns without waiting for the batch deadline.
- MUST NOT: several element failures under `AWAIT_ALL` produce any `java.util.logging` record at
  `SEVERE` level during the call.
- Evidence: `Par.mapAndCombine` and `BatchCombinedResult` Javadoc; user guide combine section;
  `cancellation-propagation.md` 1.1; changelog.

## C-5 Group under AWAIT_ALL

Precondition: `runtime.group(name, timeout).joinPolicy(AWAIT_ALL)` followed by members.

- MUST: a member that fails ends only itself; every other member runs to completion and keeps its
  own result in `results()`.
- MUST: a direct member cancellation ends that member `CANCELLED` with `CANCELLED_BY_CALLER` and
  does not cancel any other member or adopted source.
- MUST: with a declared combine, when every member succeeded the combine runs once and
  `terminalValueOrThrow()` returns its value; when any member did not succeed, the combine never
  runs, `terminalResult()` is `CANCELLED` with `ABORTED_BY_FAIL_FAST`, and `runAll` returns without
  waiting for the group deadline.
- MUST: when any member failed, `termination()` is `FAILED`, `termination().failedTask()` and
  `failedTaskName()` name the first failed member in declaration order, `failedTaskResult()` is its
  result, and `orThrow()` throws its failure; `valuesResult()` is not successful.
- MUST: when no member failed and some member was cancelled directly, `termination()` is
  `CANCELLED` with `CANCELLED_BY_MEMBER` whose `source()` is the first such member's name in
  declaration order.
- Evidence: `GroupStart.joinPolicy`, `JoinPolicy` Javadoc; user guide task-group section;
  `task-group-terminal-combine.md` section 8.

## C-6 Group under AWAIT_ALL: cancellation sources still cancel

- MUST: the group deadline expiring after some members settled ends every unfinished member
  `CANCELLED` with `DEADLINE_EXCEEDED` and cancels unfinished adopted sources; settled members keep
  their outcomes; a recorded failure still makes `termination()` `FAILED` with that member.
- MUST: a `cancelOn` source completing cancels every unfinished member; with no recorded failure,
  `termination()` is `CANCELLED` with `CANCELLED_BY_CALLER`.
- MUST: a member whose own `TaskOptions.timeout` is shorter than the group's and expires cancels the
  whole group under either policy, with `DEADLINE_EXCEEDED`.
- Evidence: `GroupStart.joinPolicy` Javadoc ("a member deadline ... still cancel every unfinished
  member"); `cancellation-propagation.md` 1.1.

## C-7 Scope termination does not depend on settle order (both policies)

- MUST: for any batch whose two elements both end `FAILED`, `termination().failure()`,
  `failedTaskResult()`, and the throwable from `orThrow()` are the same object: the failure of the
  element earlier in input order, whichever settled first.
- MUST: for any group whose two members both end `FAILED`, `termination().failedTask()`,
  `failedTaskName()`, `failedTaskResult()`, and `orThrow()` name the member earlier in declaration
  order, whichever settled first.
- MUST: a recorded failure outranks every cancellation in the scope termination: a scope with at
  least one `FAILED` member has `termination().kind() == FAILED`, even when other members were
  cancelled (by a deadline, `cancelOn`, or a direct member cancellation) before the failure
  settled.
- Evidence: `task-termination-and-scope.md` section 4; user guide "Scope termination"; changelog
  Fixed entry. Uncertainty: under `FAIL_FAST`, two failures in one batch need both elements to fail
  within the cascade window, which the public API cannot force deterministically; under
  `AWAIT_ALL` both always run.

## C-8 FAIL_FAST stays the default behavior

- MUST: under `FAIL_FAST` (the default), the first element failure cancels every unfinished
  sibling, which ends `CANCELLED` with `ABORTED_BY_FAIL_FAST`, and elements the window had not
  submitted never run.
- MUST: under `FAIL_FAST`, a group member failure cancels the other unfinished members
  (`ABORTED_BY_FAIL_FAST`), and a direct member cancellation cancels the other unfinished members,
  which end `CANCELLED` with `CANCELLED_BY_PARENT_SCOPE`; with no failure the scope termination is
  `CANCELLED_BY_MEMBER` naming that member.
- Evidence: `JoinPolicy.FAIL_FAST` Javadoc; `cancellation-propagation.md` 1.1.

## C-9 The policy is per scope

- MUST NOT: a batch or group started inside a member of an `AWAIT_ALL` scope inherit `AWAIT_ALL`:
  without its own `joinPolicy`, the nested scope is `FAIL_FAST`.
- MUST: an `AWAIT_ALL` scope nested inside a `FAIL_FAST` scope keeps `AWAIT_ALL` semantics among its
  own members while the enclosing scope is not cancelled.
- Evidence: `cancellation-propagation.md` 1.1; user guide "The policy is declared per scope and
  never inherited".
