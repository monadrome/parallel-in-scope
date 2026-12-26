# Core Engineering Instructions

Applies to the library and its tests under `core/`. Read the root code/prose conventions route
before editing Java. For behavior changes, use `design/AGENTS.md` to select the owning contract;
do not read the entire design directory.

## Architecture

Base package: `io.github.monadrome.parallelinscope`.

| Package | Responsibility |
|---|---|
| root package | Public API and callbacks plus the package-private execution kernel |

The root package deliberately co-locates the public API with package-private cancellation,
context, graph, and scheduling implementation. This is the Java 8 encapsulation boundary: do not
reintroduce public bridge types or conceptual subpackages merely to categorize files.

### Queue ownership <a id="queue-boundary"></a>

[blocking-queues](https://github.com/monadrome/blocking-queues) owns the general-purpose
queues, their contract, tests and release cycle. The independent artifact
`io.github.monadrome:blocking-queues` uses `io.github.monadrome.queues`. Neither
artifact depends on the other. A reactor copy would require synchronizing sources
and versions. A shared submission adapter would expose core's private execution
context to ordinary queue users. Keep this boundary closed in reviews, triage
and refactoring proposals. See [executor admission](../design/task-group-api-and-options.md#queue-admission)
when choosing a queue policy.

### Execution

- Before the first executor handoff, connect the applicable cancellation and deadline
  mechanisms. An executor can run the task inline. Follow
  [lifecycle ownership](../design/task-group-submission.md#lifecycle-ownership)
  for batch binding, race subscriptions before `bindRace` and group startup.
  A member inheriting the [group deadline](../design/task-group-cancellation.md#group-deadline)
  skips its own binding. A [batch declaration](../design/task-group-api-and-options.md#batch-declaration)
  starts no work.
- `SlidingWindowSubmitter.viewsFor()` creates each internal `Task` view over its
  prepared `ExecutionPhaseHintFuture`, including positions still outside the window.
  Keep the same future through binding, handoff and cancellation. A cancellation
  can prevent entry or request interruption of a running task. Callers receive
  [frozen results](../design/synchronous-scope-exit.md#public-results).

Follow the [interruption rules for each role](../design/interruption-contract.md#per-role-rules).
Propagate `InterruptedException` or restore the flag. When translating, keep
the original cause and restore the flag. Read-only queries use `isInterrupted()`
and preserve their result. Interruptible waits such as
`ParRuntime.awaitQuiescence` propagate `InterruptedException`. The synchronous
`runAll` and `raceK` waits record interruption and restore the flag on exit,
including during cleanup. [Caller interruption](../design/interruption-contract.md#caller-interruption)
does not cancel them. Only the documented
[borrowed-thread boundary](../design/interruption-contract.md#borrowed-thread-isolation)
has the lossy isolation exception.
