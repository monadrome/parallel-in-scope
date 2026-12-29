# Group Members Adopting External Futures Contract

> This document is the live contract for `adopt` group members: the motivation, cancellation,
> value handoff, exit confirmation, and the executor dependency graph. Historical source: `proposal:P0033`. The general rules for group declaration,
> token topology, and the synchronous exit remain held by
> [group-one-shot-api-refactor-codex.md](group-one-shot-api-refactor-codex.md),
> [task-group-cancellation.md](task-group-cancellation.md), and [synchronous-scope-exit.md](synchronous-scope-exit.md).

## 1. Motivation

Much concurrent work is already in flight before entering a scope: asynchronous HTTP/RPC
clients, `ListeningExecutorService.submit`, `FluentFuture` chains,
`ClosingFuture.finishToFuture()`, and cache loaders all hand over only a `ListenableFuture`.
When several such futures are joined into one structured scope, hand-writing
`Futures.allAsList` + a timeout makes the user "forget" three things:

1. `allAsList` does not cancel the remaining inputs when one input fails;
2. a timeout only stops the wait — it neither cancels the inputs nor inherits the outer scope's
   deadline;
3. pool threads waiting on external futures do not enter the executor dependency graph, so the
   starvation risk of same-pool self-waiting is invisible.

`adopt` declares an external future as a group member. It parameterizes the existing member
mechanism: the same group token, fail-fast, deadline, `cancelOn`, convergence barrier, result
freezing, and execution-exit tracking; only the member result's source changes from "an
execution the library executes" to "an adopted future". An adopted member has no execution, is
submitted to no executor, captures and replays no TTL, and is not a second execution pipeline.

User code before and after:

```java
// Before: cancellation propagation, deadline, and interruption all hand-written
List<Response> both = Futures.allAsList(profile, orders).get(2, TimeUnit.SECONDS);

// After
TaskGroupResult<Page> result = runtime.group("page", Duration.ofSeconds(2))
        .adopt(PROFILE, client.get("/profile"))
        .adopt(ORDERS, client.get("/orders"))
        .combine(PAGE, cpuPar, values -> render(values.valueOf(PROFILE), values.valueOf(ORDERS)))
        .runAll();
```

## 2. Contract

### Finite-operation boundary

- A0 Callers MUST supply a source representing one finite operation and MUST NOT adopt periodic
  scheduled futures, including through a `ListenableFuture`-typed reference. Successful periodic
  ticks do not settle the member; absent an earlier failure or cancellation, the group waits until
  its deadline and then cancels the loop. Keep periodic scheduling application-owned and structure
  each tick as its own group.
- A call whose source has static type `ListenableScheduledFuture` MUST select a rejecting overload,
  including for a one-shot source. The overload MUST carry `@DoNotCall` with actionable migration
  guidance and `@Deprecated` for tools without Error Prone support. These annotations discourage
  calls; the runtime guard does not depend on the caller enabling either diagnostic.
- Scheduled-overload rejection MUST leave the draft stage, member names, and adopted-source registry
  unchanged and MUST NOT cancel or connect the source. All four scheduled overloads MUST
  unconditionally throw `UnsupportedOperationException`, including null arguments, stale stages, and
  foreign-thread calls. They MUST NOT validate arguments, producer attribution, the owner thread, or
  the draft stage: the operation itself is unsupported, so validation must not replace rejection with
  an argument or lifecycle exception.
- After the existing argument, owner-thread, and draft-stage validation succeeds, every general
  `ListenableFuture` overload MUST reject a source whose runtime type implements
  `RunnableScheduledFuture` and whose `isPeriodic()` returns true, throwing
  `UnsupportedOperationException` before changing the draft stage, member names, or adopted-source
  registry and without cancelling or connecting the source. A non-periodic
  `RunnableScheduledFuture` MUST remain adoptable on a current stage. If its periodicity check
  advances or consumes the declaration, the outer adoption MUST reject the stale stage with
  `IllegalStateException` before registering the source.
- One-shot scheduled results remain supported through a `ListenableFuture`-typed reference. An
  arbitrary future wrapper can hide `RunnableScheduledFuture` and its periodicity query; the static
  and runtime guards do not prove that an arbitrary external future is finite. Adopting an opaque
  periodic wrapper remains a caller contract violation, with deadline cancellation as the residual
  behavior.

### Ownership and cancellation

- A1 From the moment `runAll()` is called, the group owns every adopted source. Any reason the
  group cancels unfinished members (fail-fast, group or ancestor deadline, `cancelOn`, the
  cascade of a directly cancelled member) MUST cancel the source with `cancel(true)` (every
  framework cancellation interrupts, see the
  [cancellation propagation contract](cancellation-propagation.md#every-framework-cancellation-interrupts)): the member future is a
  library-owned mirror, and when the mirror is cancelled it cancels the source with
  `wasInterrupted()` in `afterDone`. A source's listener throwing when cancelled (including an
  `Error`) MUST only be logged `WARN` and MUST NOT escape into the group's cancellation
  cascade or cleanup: the cascade cancels bound futures one by one, and an escaping `Error`
  would leave the remaining members never cancelled — with the token already terminal, the
  deadline no longer firing, and `runAll()` hanging forever. A throwing listener also makes
  Guava skip the source's later listeners (possibly including this member's settle listener),
  so when the source has completed after the cancellation, the cancelling side performs the
  settle itself, exactly once. When `runAll()` throws before admission (runtime already closed,
  inherit deadline with no outer task, preparation or start-up failure), it MUST cancel every
  unconnected source and release the registered execution slots. The same source MUST NOT be
  adopted twice within one draft (rejected by reference identity).
- A2 The connection between source and mirror (registering the settle listener) MUST happen
  after the group bind and the member binds, at the same position as `par` members' "bind
  before submit"; the connection MUST NOT be skipped because the mirror is already complete. A
  member cancelled at admission (for example a `cancelOn` signal already completed) has its
  mirror cancelled in bind, and the mirror then cancels the source; the connection still
  attempts registration so the execution slot can be released when the source settles.
  Source outcomes MUST pass through the settle callback. It records the member's end time
  before publishing the outcome. If an earlier direct listener throws an `Error`,
  Guava can skip the callback even on success. The member then remains pending
  until cancellation or the group deadline. Cancellation can confirm that the
  source settled without delivering its value to the cancelled member.
  Only Guava's `AbstractFuture` provides a final failure accessor that cannot call
  foreign code. Prefer its stored cause. Calling an arbitrary optional accessor could
  block admission or consume a caller interrupt. For other sources or no stored cause, read
  the source with Guava's interruption-restoring read, which may retry after an
  interruption. Retain the `ExecutionException` when its cause is null or inaccessible.
  A Guava callback alone loses that wrapper when it passes a null cause to the listener.
  An opaque source that throws from its own read may expose only that read error.
  The mirror MUST NOT directly copy an already-completed
  source because `setFuture` can bypass earlier listeners.
  If `addListener` throws after binding, the first outcome wins. A completed mirror MUST keep
  its cancellation or delivered outcome. The source can finish and release its execution
  slot while the callback is still reading its value. Until the mirror publishes that value,
  registration failure can still win. A pending member MUST fail with
  [`SUBMISSION_REJECTED`](task-group-submission.md#group-admission) retaining the registration
  error as the cause of `SubmissionException`. The group MUST apply its join policy and request
  `cancel(true)` on the rejected source. The error MUST NOT escape from `runAll()` or skip
  later members' handoff.
- A3 Attribution: source success is `SUCCESS`; failure is `FAILED` with `USER_CODE_FAILURE` and
  the original cause kept, and failures caused by cancellation are attributed by token;
  cancellation by a party outside the group is
  [direct member cancellation](task-group-cancellation.md#direct-member-cancellation).
  Apply the [join policy](cancellation-propagation.md#join-policy) to the remaining work.
  At convergence apply [scope selection](task-termination-and-scope.md#scope-termination)
  to frozen tasks and the committed token. Never guess the group reason from `isCancelled()`.

### Result and resource boundaries

- A4 A source's success value enters combines and frozen results as an ordinary member value: a
  combine can read every successful member; a successful group without a combine hands the
  values to the `runAll()` caller. The library MUST NOT close source values — including
  sibling values already successful when the group fails, times out, or is cancelled, and late
  values a source produces after cancellation. Resource lifecycles are managed by the source's
  own pipeline or by the recipient reading the value; a value in a frozen result is only result
  data and does not mean the library has closed or taken it over.
- Intermediate resources needing automatic closing SHOULD be registered with Guava
  `ClosingFuture`'s `DeferredCloser` and then adopted via `finishToFuture()`. The group
  cancelling that future cancels the ClosingFuture pipeline and triggers the closing of its
  registered resources; the same resource MUST NOT be owned twice by another closing protocol
  at the same time. `ClosingFuture.from(future)` itself does not close an ordinary future's
  return value — an unregistered resource must not be treated as managed.

### Exit confirmation <a id="adopted-exit" data-invariant></a>

- A5 Every adopted member occupies one slot in the group's execution-exit tracking: considered
  running at connection, released only after the source settles. If listener registration
  failed, the group MUST check for settlement and make one further attempt to observe exit on
  a still-pending source. It MUST recheck settlement if this attempt throws. A second refusal
  MUST NOT replace the member outcome. If neither cancellation nor observation succeeds, exit
  remains unconfirmed and the runtime may never reach quiescence. A callback retained before
  either refusal can still confirm exit exactly once.
  For adopted members, a true `executionExitConfirmed()` confirms source settlement.
  Cancellation can settle a future while its external producer is still running.
  The group cannot confirm producer exit or the end of asynchronous resource
  cleanup by ClosingFuture or other external mechanisms. A source ignoring cancellation
  appears in `unexitedExecutions()` when the cleanup budget is exhausted.
  `awaitQuiescence` also waits for these slots. A member
  observation's start time is the connection moment and its end time is the source's settle
  moment, written before the mirror settles, so a group report converging through the source
  reads the final end time. A group cancelled at admission converges before the connection, and
  that member's times in the group report are 0, consistent with a `par` member cancelled
  before connection; the frozen result includes real times only if the source settles and its
  [observation is available at freeze](synchronous-scope-exit.md#decision-and-boundaries). A source abandoned on admission failure also has its mirror cancelled, so
  the runtime's retention of the member future ends with it.
  If preparation fails before registration finishes, the runtime MUST
  track the attached sources as one run before releasing admission.
  Their individual exit signals remain valid even if a mirror was cancelled.
  The full tracker can never drain when later members lack slots. Sources
  abandoned before attachment receive cancellation but have no registered slot.

### Observation compatibility

- A6 A nested `runAll()` MUST include the declared producer's registered executor in
  [the admission](task-graph.md#admission-points), even if the source has completed.
  The producer must belong to the same runtime. The library cannot verify the declaration.
  Without one, the adopted member MUST NOT contribute an edge.
- A7 Adoption MUST NOT wrap, submit, cancel (other than the source), or reorder tasks
  on the producer pool. Selecting the caller's registered executor records a self-loop.
  If the source stays queued there and the group reaches its deadline while waiting for it,
  the group ends `CANCELLED` with `DEADLINE_EXCEEDED` and cancels the source.

## 3. Rejected alternatives <a id="adoption-alternatives"></a>

- **Starting the source with a `parAsync` supplier** would miss existing cache
  and client futures and require a second context and executor policy. A batch
  variant would first need to specify which thread refills the window on
  third-party completion.

- **Throwing from `runAll()` on a failed connection** strands already bound members and can
  skip later submissions under `AWAIT_ALL`. The existing member handoff failure path keeps
  both policies consistent. Treating rejection as proof of exit would hide work still in flight.
  Repeated retries or background polling could add unbounded work for a broken source.

- **Rejecting all runtime instances of `ListenableScheduledFuture`**: one-shot and periodic sources
  share that interface, which exposes no periodicity query. Such a check would also reject the
  supported one-shot migration path. The static and `RunnableScheduledFuture` guards make common
  mistakes conspicuous without claiming to prove that an arbitrary external future eventually
  completes.
- **Unwrapping implementation-specific scheduled wrappers**: there is no general public delegate
  query, and reflection into JDK or Guava internals would bind the library to private implementation
  details without covering arbitrary user wrappers. Only the standard periodicity interface is
  inspected; an opaque wrapper retains the finite-operation caller obligation.
- **Copying immutable-collection rejection semantics wholesale**: Guava's immutable mutators
  override inherited operations, so widening the receiver does not bypass runtime rejection.
  Here argument overload selection is static. Keep the existing draft validation order and
  argument-error vocabulary instead of unconditionally throwing `UnsupportedOperationException`.

- **Adopting a list of futures as a batch.** Existing futures leave no mapper for the
  library to run and no submission for the window to throttle. For a dynamic number of
  inputs, loop over the adoptions and read by the saved keys.
- **Async handles and [chaining](../docs/en/design/idea-graveyard.md#composition)**
  would let work escape the scope. Keep synchronous exit and frozen `TaskGroupResult`s.
- **The group closing arbitrary sources' return values**: this requires the group to understand
  external resource lifetimes and risks closing a value twice. Adoption leaves
  ownership of a returned resource unchanged. The recipient closes it only
  when the application transfers that responsibility. A `ClosingFuture` pipeline
  closes only registered resources, and settlement need not wait for asynchronous
  close. Revisit only if neither ownership model can serve a concrete use case.
- **Withholding values in frozen results**: the member termination stays `SUCCESS`; replacing the
  value with null would fabricate the result; whether the resource has been released by an
  external mechanism is a separate fact.
- **Inferring closing behavior from `T extends AutoCloseable`**: implicit behavior cannot
  express releases like "return to the connection pool", and may double-close with an external
  pipeline.
- **Adapting `ClosingFuture` specially**: `finishToFuture()` is already a `ListenableFuture`
  and is adopted as an ordinary source; cancelling it cancels the pipeline and triggers its
  registered resources' closing. Close completion is outside A5's wait scope.
- **Mandatory producer `Par`**: a future completed on a client's IO thread belongs to no
  registered executor; mandating one fabricates edges.
- **Adopted members accepting `TaskOptions`**: member-level timeout is not provided for now — the group deadline is already the
  liveness source, and it can be parameterized when real use cases appear.
