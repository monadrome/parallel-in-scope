# Executor registration

[Register the physical pool](../user-guide.md#build-the-execution-topology)
so `ParRuntime` can check its rejection handler.

## The Executor contract and rejection policies

An executor must run each accepted task exactly once. A silent discard leaves
the result waiting for a task that will never run.

| `ThreadPoolExecutor` handler | Effect |
|---|---|
| `DiscardPolicy` or `DiscardOldestPolicy` | `build()` rejects a pool with either visible policy. |
| `AbortPolicy` | A rejected submission becomes `SUBMISSION_REJECTED`. |
| `CallerRunsPolicy` | Under load the submitting thread runs the task inline. Keep the pool open until work finishes, since shutdown silently discards the task. |

## Visibility: register the physical pool

`newFixedThreadPool` and `newCachedThreadPool` expose a `ThreadPoolExecutor`.
`newSingleThreadExecutor`, Guava's `listeningDecorator` and `ForkJoinPool` do
not expose a `ThreadPoolExecutor` rejection handler. Registration accepts them
silently. TTL wrappers allow inspection but cause double context capture and a warning.
For one visible worker, construct the pool directly.

```java
ExecutorService reportPool = new ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
```

## Interpreting a dependency

Once the pool reaches `corePoolSize` it offers work to the queue before growing.
A buffering queue can strand a child behind the workers waiting for it, even with
a high `maximumPoolSize`. A zero-capacity `SynchronousQueue` cannot hold that
child. If handoff fails, the pool tries to grow or invokes its rejection handler.

The [executor dependency report](diagnostics.md#observe-nested-work) includes both cases and
executors whose queues are opaque. The application decides which dependencies warrant attention.
