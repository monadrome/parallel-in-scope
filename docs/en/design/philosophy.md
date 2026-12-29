# Subtractive Design: `parallel-in-scope` Design Review <a id="introduction"></a>

> **Enforce what we know, diagnose what we suspect, and delegate what we don't control.**

Ten workers were waiting for their own children, all queued behind
those same workers. No thread appeared as `BLOCKED`.

## Declaring a batch with `Par.batch` <a id="the-central-api-parmap"></a>

Before parallelizing a loop, decide who waits, for how long, and who stops the work.
Here the caller gives 100 requests five seconds and allows up to ten at a time
on the I/O pool. The example uses [the development API](../user-guide.md#batch).

```java
TaskBatchResult<String> replies = io.batch("fetch", Duration.ofSeconds(5))
        .parallelism(10)
        .map(urls, this::fetch)
        .runAll();
```

`map` declares the work. A single terminal call starts the clock, captures context and
waits for the outcome. The same declaration can end in `runAll()`, add a final report with
`combine` before `runAll()`, or ask for the first *k* successes with `raceK(k)`.
This lets the caller choose the result before any request leaves the process.

By default the first failure in `runAll()` cancels unfinished siblings. `AWAIT_ALL`
lets them finish independently. Both policies preserve failures and respect deadlines
and parent cancellation.

## Prepare, bind, then submit

Every element has its execution future prepared before cancellation and timeout wiring. Binding
finishes before any task is submitted, including tasks that an executor runs on the caller.
The sliding window controls admission of those same prepared futures; there are no placeholders or
later delegate swaps. Public execution waits for terminal results and bounded cleanup, then returns
frozen results.

## Count failures and cancellations separately

When one replica wins a [race](../user-guide.md#race-k), cancelling the other requests
is expected. If a task fails and triggers fail-fast, counting its cancelled siblings as
failures inflates one error into many. Use the [task outcome](../user-guide.md#task-future-attribution)
to distinguish them. The application decides which cancellations deserve attention.

## Two cancellation exceptions

A checkpoint can stop a CPU-bound loop where an interrupt alone cannot.
`LeanCancellationException` skips stack collection for this common exit. An ordinary
`CancellationException` thrown by application code keeps its stack. Read the
[cancellation reason](../reference/cooperative-cancellation.md#cancellation-sources)
from the result.

## Sliding-window scheduling

`parallelism` bounds submitted, unfinished work per batch. The registered executor owns
the queue, thread creation and rejection policy.

## Explicit execution context and executor dependencies <a id="explicit-execution-context-and-deadlock-visibility"></a>

Only a running task has an internal `TaskExecutionContext` for nesting, deadlines and cancellation.
Raw submissions to an executor do not inherit this context.

A single request may wait from pool A to B while another waits from B to A.
Only the combined view shows the cycle. Each `ParRuntime` keeps an
[executor dependency report](../reference/diagnostics.md) across requests.
Tests can inspect all dependencies and one cycle per cyclic component. The report
uses the executors selected at admission, even for a combine that never runs.
With `CallerRunsPolicy`, a task can run on a different pool's thread. The waits
may never have overlapped, so the report alone cannot justify rejecting a submission.

An idle worker can become busy between a pool inspection and submission.
The library can enforce a batch's `parallelism` limit because it controls the
window slots and claims one before handing each element to the executor.

## Deliberate boundaries <a id="closing-principle"></a>

Typed groups cover independent operations with different return types. Retries,
streaming input and general workflow composition stay with the caller. The
[API trade-offs](idea-graveyard.md) guide explains where to handle each concern.
