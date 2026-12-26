# Boundaries to inspect

## Protect shared producers <a id="ownership"></a>

For a finite Guava `ListenableFuture` already in flight, inspect `docs/en/user-guide.md#adopted-futures`. Starting the group gives it cancellation rights over the adopted future. A shared cache lookup must survive an individual request's cancellation if other callers depend on it. In that case adopt a fresh `Futures.nonCancellationPropagating(shared)` wrapper per group. Verify the Guava version. The group observes the wrapper's settlement. The producer may continue running.

Keep one owner for closing returned resources, including on late success. Avoid adopting a periodic schedule. For a `CompletableFuture` bridge, decide whether the caller wants the entire outcome or just a value and exception, and check both cancellation directions before assuming propagation.

## Separate cancellation from exit <a id="lifetime"></a>

Trace the timeline from the caller's deadline to the worker's last use of shared resources.

- A timeout on a wait alone can leave work running. Cap the client timeout by both its own limit and the remaining scope budget. Check cancellation separately. Skip the call and report the timeout if the budget is exhausted or below one client timeout unit. For example, 500 microseconds truncates to zero whole milliseconds, which some clients interpret as unlimited. See the [client budget example](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/docs/en/reference/cooperative-cancellation.md#client-budget). In a nested task, use `par.batchInheriting(name)` on the 0.7.0 development line or `BatchOptions.inheritTimeout(name)` on 0.6.0 to inherit the outer deadline. An inner timeout cannot extend that deadline.
- Make CPU work cooperative with `Checkpoints.checkpoint()` at useful boundaries. Preserve interruption and cancellation when mapping exceptions. Check which client operations actually respond to interruption.
- Distinguish a result becoming available from the execution exiting. For direct tasks and the combine, inspect `executionExitConfirmed()` and `unexitedExecutions()`. These are frozen at return. Check each nested scope separately. An outer mapper can exit while a nested worker still uses a shared connection. Keep the resource with its actual owner until the last user exits. A cleanup grace period bounds waiting and cannot force a worker to exit. For adopted work see [ownership](#ownership).
- At application shutdown, stop new work, close the owned runtime and check quiescence while workers still have their dependencies. Let owners shut down pools and clients. Observe the host's shutdown budget.

Read `docs/en/reference/cooperative-cancellation.md` and the resource ownership and shutdown guidance in `docs/en/user-guide.md#interruption-and-cleanup`. Verify any abort-hook API against the installed version.

## Trace a stalled request <a id="diagnosis"></a>

Trace a single request and identify physical pools behind the names. For a stalled nested call, check worker availability, queue capacity, rejection policy and whether the submitting task waits on its own executor. A dependency cycle alone cannot establish a deadlock. Avoid silent discard handlers. A semaphore acquired inside a task cannot bound work already queued.

For latency separate time waiting for a window slot from worker run time. Missing exit snapshots cannot be counted as failed business calls. Use structured results for outcome counts. Read the matching `docs/en/reference/diagnostics.md`. The dependency reporting API differs between 0.6.0 and 0.7.0.

## Keep context and retries scoped <a id="integrations"></a>

Ordinary ThreadLocal and MDC data do not automatically follow the task. Inspect TTL bindings and explicitly restore diagnostic context on pooled threads. Propagating a binding can share mutable objects. Keep authorization inputs explicit.

Place retries, circuit breakers and Sentinel entries around individual calls on the worker. Preserve cancellation through exception translation and retry backoff. Avoid counting cancelled siblings as downstream failures. With Spring, stop the runtime before destroying pools.

For 0.6.0 read `docs/en/user-guide.md#integration-recipes`. On the development line use `docs/en/recipes.md` for client budgets, callbacks, metrics, tracing and future adapters. The MDC bridge stays in the user guide. See `integrations/README.en.md` and its adapter sources for concrete wiring.
