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

Two invariants to respect:

- Parent propagation is wired in the `CancellationToken` constructor;
  `CancellationToken.bind()` wires the deadline timer and fail-fast. Every
  execution path binds **before** submitting, including `Par.submit`,
  [batch terminals](../design/task-group-api-and-options.md#batch-declaration)
  and `TaskGroup.start`, because submission can run an execution on the
  submitting thread, and the deadline is that path's only source of liveness.
  The deadline itself lives in the token (min of the requested deadline and
  the parent's).
- Every element's caller-visible `Task` view wraps its prepared
  `ExecutionPhaseHintFuture` from creation on, whether or not the element has
  reached a free parallelism slot. There are no placeholders and no later
  bind step: `SlidingWindowSubmitter.viewsFor()` builds the views, the caller
  binds them, and `submitAll()` only decides when each prepared future enters
  the pool. Cancelling a view therefore reaches the thread running its execution.

Interruption rules (P1-P4): never swallow `InterruptedException`; rethrow it,
restore the flag, or translate with the original cause and restore the flag.
The thread owner chooses post-interruption policy, so blocking APIs propagate
`InterruptedException`. Clear a flag only immediately before throwing that
exception or when the method is the documented sole consumer of the signal;
otherwise inspect with `isInterrupted()`. Read-only query methods must not
change their result or throw merely because the calling thread is interrupted.
The synchronous `runAll` and `raceK` calls deliberately wait uninterruptibly
and restore the flag, including their bounded cleanup waits. Caller interruption
does not cancel these executions. `ParRuntime.awaitQuiescence` remains interruptible.
