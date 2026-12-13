# Executor registration

[Register the physical pool](../user-guide.md#build-the-execution-topology)
so `ParRuntime` can check its rejection handler and identify waits that could starve workers.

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
`newSingleThreadExecutor`, Guava's `listeningDecorator` and `ForkJoinPool` hide
the information needed to detect starvation. Registration accepts opaque executors
with a warning. TTL wrappers allow inspection but cause double context capture.
For one visible worker, construct the pool directly.

```java
ExecutorService reportPool = new ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
```

## Starvation-prone pools

Once the pool reaches `corePoolSize` it offers work to the queue before growing.
A buffering queue can strand a child behind the workers waiting for it, even with
a high `maximumPoolSize`. A zero-capacity `SynchronousQueue` cannot hold that
child. If handoff fails, the pool tries to grow or invokes its rejection handler.

The [executor wait report](diagnostics.md#observe-nested-work) records waits
on pools with visible buffering capacity and warns when a cycle forms.
