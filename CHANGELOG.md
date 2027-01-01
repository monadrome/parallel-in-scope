# Changelog

## [Unreleased]

### Added

- Use `recordScopeLifecycleMetrics()` to count starts, calls that throw before returning
  a result, recovery failures and cleanup wait outcomes by scope kind. It also enables
  result counts and timings. Read `runtime.scopeLifecycleMetrics()` or export these
  metrics separately with `ScopeLifecycleMetricsBinder`.
- Bind typed inputs to a batch or group with `binding(TRACE, id)` on `ScopeStart<S>`
  before declaring work. Use `BatchOptions` for reusable batch settings and `TaskOptions`
  for a group member or combine. Read the same `ScopeLocal.named("trace")` key with
  `get()` or `find()`. An adopted producer keeps its original execution environment.
  TTL propagation is unchanged.
- By default bindings stay available through user cleanup. On a group or batch start
  or `BatchOptions`, `revokeBindingsOnClose()` revokes that run's own bindings after
  bounded cleanup, before the terminal call returns or throws. Both reads then throw
  `IllegalStateException`, including in tasks that inherited the binding. Earlier
  `ScopeContext.capture()` snapshots remain readable. A new snapshot omits revoked keys.
- The [standalone E2E project](e2e/README.en.md) checks HTTP responses and Prometheus
  counters for successful batches, mixed downstream outcomes and a winning race.
- Enable cumulative scope and task outcomes with `ParRuntime.builder().recordStats()`.
  Each scope contributes to a fixed size range. Add `recordTimings()` for scope and cleanup
  duration, task wait and execution time, and counts of tasks without timing samples.
  `preSubmissionDuration()` and `dispatchDuration()` split the wait of observed executor
  tasks at submission. Adopted futures keep only their original wait and execution samples.
  `neverStarted()` and `missingObservations()` explain the `untimed()` total.
  Pass a fixed set of operation names to report them separately. Read `runtime.stats()`
  directly or bind the [optional Micrometer adapter](micrometer/README.md) once per runtime.
  The default binder aggregates failures and cancellations separately. Use `withReasons()`
  to split them by cause. The [quote sample](integrations/README.en.md#count-returned-results-with-micrometer) binds
  an application-supplied registry during configuration. Core dependencies are unchanged.

### Changed

- `raceK` and combined batches now release admission after initial handoff, like
  ordinary batches and groups. Expect lower `activeAdmissions()`, `inFlight()`
  and `pis.runtime.admissions.active` during result waits. Use
  `awaitQuiescence` for shutdown. A later failure in a service shutdown
  callback leaves the scope result intact.

- `TaskOptions` now holds application inputs by reference. Its methods still return
  immutable options, but bound values can be mutable. The Error Prone `@Immutable`
  annotation was removed. Downstream classes annotated with `@Immutable` that store
  `TaskOptions` may need to change to pass that check.

- Contributor documentation now groups contracts and trade-offs by
  [topic](design/AGENTS.md). The standalone ADR files have been retired.
  Use the [old record lookup](design/decision-log.md#former-records) to
  update bookmarks. Record new decisions beside their rules, following
  [documentation maintenance](contributing/documentation.md). Library usage is unchanged.

- For failure and cancellation, `ImmediateResult.valueOrThrow()` and both `asFuture().get`
  overloads now use only the throwable's class name as the `ExecutionException` message.
  This preserves the original cause even if its `toString()` throws. Read `getCause()`
  for the original exception.

- Run [static preflight](verification/static-policy.md) with
  `python3 scripts/check-all.py` on a clean checkout. The optional local pre-push
  hook checks branch updates. CI also checks development pushes and manual runs.

- Contributor checks now validate Java declarations, consumer examples, repository
  configuration and delivery routes. API removals require new content in Unreleased.
  Run the [static checks](verification/static-policy.md) with the build JDK and the
  documentation dependencies. The library API is unchanged by these checks.

### Fixed

- Cancellation and cleanup now report failures even while an application
  holds the first exception's monitor. The library keeps the original
  exception by reference and reports each later failure by class name.
- A temporary failure to start a timeout worker could leave siblings
  running and the caller waiting after a checkpoint confirmed expiry.
  Timeout delivery now retries, including for alarms accepted before
  their clock owner closed.
- A nested task with a shorter deadline can no longer regain time across
  clock wrap after its enclosing deadline has expired.
- A timed wait could return an ordinary timeout while a resource callback
  delayed the interrupt for an already cancelled request. A wait that acquired
  nothing now reports that cancellation.
- When a member's shorter deadline cancels a group, a sibling with time left
  now reports cancellation on an unsuccessful wait or sleep even if the
  timer callback has yet to run.
- A failed handoff during cancellation could interrupt a worker before its
  resource received the registered abort. Batch and group cleanup now reach
  the remaining aborts even when another callback is still running.
  An enclosing wait also reaches a nested inline task's active abort
  before interrupting their shared worker if registration completed before
  the abort pass. During registration the interrupt can arrive first.
- When a worker throws from `interrupt()`, cancellation reaches the task's
  completion listeners, other workers and pending submissions. The scope
  handles each worker's refusal independently. It preserves the first
  checked exception or `Error` even if an earlier worker threw a runtime
  exception. If a settlement listener throws after its own worker refused
  interruption, the refusal still determines what reaches the caller.
- Nested batches and groups now share one timer for an inherited deadline.
  A checkpoint that detects expiry first lets the enclosing scopes recognize
  the timeout before the task responds. A late notification for a finished
  member with a shorter timeout cannot cancel its group. Once a timeout
  wins, a successful last member no longer submits the combine to an
  executor that could reject it and mask the timeout.
- Closing the runtime that set a deadline no longer strands a nested scope
  on another runtime when its timer was already scheduled.
- Cancellation now reaches a batch's pending submission signal under both
  join policies, even when all elements have settled and a refill is still
  blocked in the executor. A blocked handoff on the caller's own thread
  can still delay return.

- At the maximum clock reading, a checkpoint could cancel an internal task
  with no deadline even though its remaining budget was positive. Binding
  and checkpoints now agree. Public timeouts still resolve to finite
  deadlines and require no migration.

- A batch or group now requests a warning when cleanup times out even if
  it returns a result. Check the exit and observation details separately.
  Each runtime tries to start one logging daemon at construction.
  A blocked handler cannot exhaust the deadline pool. Requests hand
  off messages without capturing their thread locals. Build the runtime at application
  startup, outside requests. A busy runtime drops further
  announcements. Use the returned result to decide whether cleanup remains.

- `ParRuntime.Builder.build()` now starts the deadline timer and its first
  cached worker. The timer no longer inherits the first request's thread
  locals through lazy thread creation. A failed first copy cannot strand
  a queued alarm. TTL agents can still transmit context when scheduling.
  Registered thread-local hooks must return promptly and touch only
  their own slot. Blocking initialization can stall all alarms and a
  custom removal hook can restore context during thread creation.
  Build at application startup in a non-daemon thread group without
  request state. Ordinary inheritable values must tolerate copying to
  both the timer and its workers. A daemon thread group, startup failure
  or exceeding the ten-second worker startup budget fails construction.
  Interruptions leave the budget intact. A custom thread that refuses
  to restore its interrupt flag can no longer mask the startup result.
  On older JDKs the builder also checks the pool shutdown permission
  (`modifyThread`) before starting any service. If startup fails,
  secondary pool shutdown warnings use the diagnostic worker so a
  blocked handler cannot delay rollback.
  Deadline installation, removal and shutdown defer pending interrupts
  until after releasing service locks. A custom thread can still refuse to restore its own flag.
  Registered executors remain application-owned.

- `ParRuntime.awaitQuiescence` now waits for all internal services to accept
  shutdown. A blocked or failed shutdown can no longer report success.

- If group preparation fails, `awaitQuiescence` now waits for attached
  external futures that refused cancellation. Complete those sources
  before expecting the runtime to drain.

- A failed `cancelOn` registration or deadline bind releases the batch token
  from its parent even when no mapper could start. The caller still receives
  the original exception.

- Release the batch cancellation token even when copying inputs throws a checked
  exception. The original failure still reaches the caller.

- Reject a stale group stage before validating a producer in ordinary `adopt` calls.
  A future that runs the group from `isPeriodic()` can no longer revive the declaration.

- A combined batch skips the combine when a mapper returns partial data after a cancellation
  callback aborts its work or when it observes cancellation at the handoff check.
  If the combine records a failure during cancellation, `termination()` and `orThrow()`
  report that failure. Successful element values remain available through `batchResult()`.

- Keep batch reports on one line and use the exception class name if reading the message throws.
- Preserve the original task failure when its `toString()` throws. A batch could raise an
  assertion error and a group could stay blocked even after its deadline.
- Size the execution window of plain batches, combined batches and races from the copied inputs.
  A concurrent size change could leave a nonempty batch waiting until its deadline.
  An empty snapshot now follows the same rules as an initially empty collection.

### Breaking changes

- Cancellation and cleanup preserve the first failure that the operation
  would rethrow. Use the separate diagnostic records for later failures
  when migrating code that checks `getSuppressed()`. For task handoff, cancellation, result
  publication, cleanup and shutdown, filter logs by operation and exception
  class. Capture messages and stack traces in application code. A late
  failure can stay at `DEBUG` even when Java attaches a `close()` failure.
  Record each close failure at the resource boundary if you need that detail.
  Route synchronous task listener exceptions through the `FailurePreservingFuture`
  logger. For uncaught failures on runtime-owned service threads, use the
  `ParRuntime` logger in place of the JVM default uncaught exception handler.
- If you tried scope inputs in an earlier 0.7.0 development snapshot, update calls
  and method references, then recompile. Names make missing inputs identifiable.
  `find()` lets a caller read an optional value once, avoiding a separate presence
  check that could race with revocation.

  | Earlier snapshot | Replacement |
  |---|---|
  | `ScopeContext.current()` | `ScopeContext.capture()` saves a snapshot that stays readable after revocation. |
  | `ScopeLocal.create()` | `ScopeLocal.named("tenant")` with a nonblank diagnostic name. Share the key object. |
  | `key.bound()`, `key.orElse(value)` | `key.find().isPresent()`, `key.find().orElse(value)` |
  | `where(key, value)` | `binding(key, value)` |
  | `selectInputs(TRACE)`, `selectInputs()` | `inheritOnly(TRACE)`, `inheritNone()` |
  | `without(TENANT)` on a start or options | `inheritExcept(TENANT)` |
  | `context(saved)` | `baseContext(saved)` |

  Review chains before renaming. Only the last inheritance choice applies, including
  `inheritAll()` (the default) and `baseContext`. Combine repeated exclusions into
  `inheritExcept(A, B)` or compute a single allowlist. Filter saved data directly
  with `baseContext(saved.without(TENANT))`. The snapshot API keeps `without`,
  `select` and `orElse`.

  Changing the source can no longer silently erase explicit inputs. The last
  `binding` per key always wins, even when declared first. To migrate
  `where(TENANT, value).without(TENANT)`, remove the explicit binding and use
  `inheritExcept(TENANT)` alone. For a complete reset, start with fresh settings.

- Recompile clients built against 0.6.0 or earlier development snapshots that call
  `GroupStart.closeGrace`, `GroupStart.cancelOn` or `GroupStart.joinPolicy`. These methods
  moved to `ScopeStart<S>` and their erased return type changed from `GroupStart` to
  `ScopeStart`. The source calls still work, but replacing the jar alone can cause
  `NoSuchMethodError` even in clients that only use groups.

- Removed `Par.map`, `Par.raceK` and `Par.mapAndCombine`. All three now share one
  batch declaration with an explicit synchronous start. Update calls and method
  references, then recompile.

  | 0.6.0 | Development version |
  |---|---|
  | `par.map(items, fn, options)` | `par.batch(options).map(items, fn).runAll()` |
  | `par.raceK(k, items, fn, options)` | `par.batch(options).map(items, fn).raceK(k)` |
  | `par.mapAndCombine(items, fn, options, cpu, merge)` | `par.batch(options).map(items, fn).combine(cpu, merge).runAll()` |

  Keep reusable `BatchOptions` or start with `par.batch(name, timeout)` or
  `par.batchInheriting(name)` and set options before `map`. Keep each draft on
  its creating thread and use it once. Only `runAll()` or `raceK(k)` reads the
  collection, resolves inherited context and starts the execution budget. If Java
  infers `Object` for a mapper such as `item -> null`, specify the types at
  `map`, for example `par.batch(options).<Item, Price>map(items, item -> null).runAll()`.

- To try the upgrade on a single-worker pool, compare the
  [0.6.0 caller](verification/consumer-migration/Before.java) and
  [updated caller](verification/consumer-migration/After.java).
  Run `mvn -B -ntp -Dmaven.test.skip=true -Dmaven.javadoc.skip=true clean install` on JDK 25,
  then `python3 scripts/check-consumer-migration.py` from this checkout. Maven resolves 0.6.0
  and reads the installed development build offline. The old source must fail to compile
  against the new API. Both matching versions must reject the nested submission while
  the only worker is busy. The new pool applies direct handoff to every submission.
- Rename `ImmediateResult.failure()` to `throwable()`. Update calls and
  `ImmediateResult::failure` references to `throwable()` and `ImmediateResult::throwable`,
  then recompile. Both failure and cancellation carry a throwable. To count only failures,
  check `result.failureCause() != null` or use the failure branch of `fold`.
  `ScopeTermination.failure()` and `TaskExitObservation.failure()` keep their names.
- Rename `ParRuntime.executorWaitReport()` to `ParRuntime.executorDependencyReport()`
  and `ExecutorWaitReport` to `ExecutorDependencyReport`. Update imports, nested
  type references such as `ExecutorWaitReport.Component`, and method references,
  then recompile. The report describes executor choices made during nested calls.
  An edge does not establish that a thread blocked.
  If you filter recording failures by exact logger name, change
  `io.github.monadrome.parallelinscope.ExecutorWaitGraph` to
  `io.github.monadrome.parallelinscope.ExecutorDependencyGraph`. Package filters still work.
- The dependency report now includes every registered executor selected
  by a nested admission, including opaque, inline and direct-handoff executors.
  Cycles can include rejected tasks and skipped combines. The runtime no longer
  warns about cycles or opaque executors. For cycle alerts, read the report explicitly.
  For visibility checks, inspect your executor registrations at setup. Inspect
  `dependencies()` via `from()` and `to()` for the executor pairs your application
  cares about. Review tests that assume `cyclicComponents().isEmpty()` for handoff
  pools. Use executor metrics to determine whether work is making progress.
  Holding a report after shutdown no longer keeps the executors reachable.

- Removed both `rejectEnqueue` overloads from `BatchOptions` and `TaskOptions`, the
  `SubmissionAwareBlockingQueue` adapter and the warning for an ineffective flag. Recompile
  callers. Remove `.rejectEnqueue(false)` and keep your existing executor configuration
  unless it uses the removed adapter. Replace getter checks with the application's executor
  configuration. If you used the adapter for fixed-capacity buffering, you can replace it
  with `new ArrayBlockingQueue<>(capacity)`.
  Remove `.rejectEnqueue(true)` and review nested waits. The flag had no effect on ordinary
  queues. For a pool that must never buffer, use `new SynchronousQueue<>()` and choose
  its rejection handler. This affects
  **every** submission and allows handoff to a waiting worker. It cannot reproduce selective
  refusal on a shared pool. Separate workloads with different policies or supply an executor
  that implements them. Keep synchronous waits outside pools needed by the awaited work.
- Core no longer brings in `io.github.monadrome:blocking-queues`. Declare that dependency
  directly if you use its queues. For dynamic capacity, use
  `io.github.monadrome.queues.ResizableBlockingQueue` and its `setCapacity` method.

## [0.6.0] - 2026-12-17

### Added

- Contributors can now [find each shared execution rule by decision](design/AGENTS.md#invariant-owners).
  When moving a shared rule, move its marked heading and update the matching owner link.
  The design route check flags missing, duplicate and misdirected declarations.
  Agent instructions now route checks by task and delivery path. Library APIs are unchanged.

- Add [JMH benchmarks](verification/benchmarks/README.md) for batches and groups, failure and
  cancellation, executor admission, context propagation, checkpoints, runtime diagnostics and
  frozen result reads. Run them with the opt-in `benchmarks` Maven profile.

- Add `Par.raceK(k, elements, function, options)` and its frozen result `BatchRaceResult`: the
  first `k` successful elements win, and every unfinished element is cancelled with
  interruption. A won race's `termination()` is `SUCCESS`, and the cancelled elements read the new
  `CancellationReason.Kind.QUORUM_REACHED`. A failure, rejection, or cancellation is a miss. The
  miss that leaves fewer than `k` successes reachable ends the race with its own cause. The
  deadline, `cancelOn`, and enclosing-scope cancellation stop the race as for `map`.
  `winnerIndices()` lists the winners in acceptance order, and `winnerValuesOrThrow()` returns
  their values. Before, a caller signalled `cancelOn` from inside the `k`th element, which
  cancelled that winner too, and the batch then read `CANCELLED`.
  Exhaustive `switch` statements over `CancellationReason.Kind` need a `QUORUM_REACHED` case.

- Add `Checkpoints.onCancellation(AutoCloseable)` and `Checkpoints.Registration` (beta): close a
  resource, such as an OkHttp `Call` (`call::cancel`), a JDBC `Statement`, or a socket, when the
  task's scope is cancelled, to stop a call that does not respond to interruption. The abort runs
  at most once, on the cancelling thread, for every cancellation source; it runs at once if the
  scope is already cancelled; it ends with the registration or the task's execution. Abort
  failures are logged at `DEBUG`. After an abort runs, a late failure is logged at `DEBUG`
  unless it carries a suppressed exception, in which case it stays at `WARN`.
  A task whose abort ran reads the scope's cancellation even if the
  aborted call then returned a value or threw an exception first; an `Error` stays a failure.

### Changed

- `TaskGroupResult.resultOf(String)` now reads the group's frozen member map directly, avoiding
  a scan of the declaration order on every named lookup. Keys, positions and errors are unchanged.

- Successful batches now answer `orThrow()` and `failedTaskResult()` without scanning the
  elements. Successful batches and groups also count outcomes directly from their size.
  Group counts include the terminal combine when present.

- `Checkpoints` blocking adapters are deadline-aware. Inside a scope with a deadline, an adapter
  without a timeout (`checkTake`, `checkPut`, `checkGet(future)`, `checkAwait(latch)`,
  `checkJoin(thread)`, `checkAwaitTermination(executor)`) and `checkSleep` wait at most the
  remaining deadline and then throw `LeanCancellationException` with the scope reading
  `DEADLINE_EXCEEDED`, without waiting for the deadline timer. An adapter with a timeout waits the
  shorter of its timeout and the remaining deadline and then returns its ordinary timeout result
  (`false`, `TimeoutException`, or a still-alive thread); the deadline is recorded, so the next
  checkpoint throws. Before, an adapter waited its full timeout unless the engine's interrupt
  reached it, so a late timer delayed every adapter. Every other cancellation source wakes a
  waiting adapter through an interrupt the library confines to that adapter call. Behavior without
  a deadline, and outside a task, is unchanged. Migration: code that treated a timed adapter's
  `false` as "the resource was busy" may now see it at the deadline as well; the next checkpoint
  throws the cancellation, so a retry loop through `Checkpoints` stops by itself.
- Contributor workflow change. Look up deferred proposals and past probes in the
  [decision log](design/decision-log.md#deferred-questions). Reopen a question under a fresh
  ID after maintainer confirmation. Follow the subject routes in `AGENTS.md` for maintenance
  tasks previously in the root lists. To analyze historical delivery records, follow the
  [sample recovery instructions](verification/delivery-ledger.md) before running the report.
- Contributor tooling only, no library change: the repository no longer tracks agent skills,
  the refactoring-review engine, or the review benchmark CLI (`.agents/skills/`,
  `scripts/refactoring-review.py`, `tools/llm-review-bench/`); each contributor brings an agent
  workflow through untracked local instructions. The project's conventions, commands,
  operations, documentation, and delivery rules moved to `contributing/`, and the root
  `AGENTS.md` names gates instead of skills. The refactoring-review rules stay in
  `refactoring-review/`.

- Library-managed tasks now use a smaller single-use context wrapper. Each task still captures
  its own context. Each batch reuses one refill callback. Each task uses one observation
  callback for its two completion signals. No caller changes are needed.

### Fixed

- A group now keeps the original startup error and requests interrupting cancellation of
  every adopted future, even if cleaning up an earlier member fails. A throwing recovery
  listener can no longer prevent the group from publishing completion.
- If an adopted future throws while registering its completion listener after admission,
  `runAll()` now returns the group result. A value, failure or cancellation already published
  by the group member still wins. A finished source can still be delivering its value.
  If the member is pending, it reports `SUBMISSION_REJECTED`, the group requests
  cancellation of that source, and `AWAIT_ALL` continues with the other members. If your code
  caught the registration exception around `runAll()`, check the member's
  `failure().getCause()` after testing its failure kind. The runtime still needs evidence
  that the source finished before it can confirm exit.
- A batch now finishes reporting a rejection even if the executor attaches a completion
  listener that throws an `Error` and then rejects the task. A failed listener could
  previously leave `Par.map` waiting after its deadline or hide the original rejection.
- A batch now stops submitting new work as soon as it observes cancellation, even while
  filling the initial window. A race winner could previously trigger an extra handoff.
  If the executor rejected it, that candidate reported `SUBMISSION_REJECTED` instead of
  `QUORUM_REACHED`.
- A batch now records a checked exception thrown by an executor during submission even if the
  exception's `toString()` throws. Formatting the exception could previously leave the batch
  waiting. Rejected elements keep the original cause.
- After a batch stops submitting tasks, late completions no longer scan the remaining elements
  again. This avoids repeated cleanup when many tasks are still running at the time of rejection
  or cancellation.

- Log a late `InterruptedException` as a warning when the cancellation interrupt was refused.
  When a worker thread's `Thread.interrupt()` threw (for example a `SecurityException`), the
  engine still recorded the interrupt as delivered, so an `InterruptedException` the task threw
  on its own afterwards was logged at debug level as if the cancellation had caused it. The
  delivery is now recorded only after `interrupt()` returns, and the runner reads that record
  only after the delivery finishes.

- Settle an element whose executor handoff threw an `Error` before logging the `Error`. A
  logging backend that blocked used to hold the element, and every element failed with it,
  pending until the log call returned.

- Correct the documentation of `TaskExitObservation.waitTime()`, `submitTimeNanos()`, and
  `totalTime()`. The submit reading is taken when the library prepares the task, not when the
  executor accepts it, so `waitTime()` also counts a batch element's wait for a slot in the
  `parallelism` window and a terminal combine's wait for the tasks it combines; the Javadoc
  called it "the queue wait duration". Behavior is unchanged. A dashboard that charted
  `waitTime()` as executor queue time should read pool queue depth from executor metrics
  instead.

### Breaking changes

- Log through SLF4J instead of `java.util.logging`. The
  library now depends on `org.slf4j:slf4j-api` and ships no provider, so its records go to your
  application's SLF4J backend under the same logger names (`io.github.monadrome.parallelinscope.*`).
  Levels map `SEVERE` to `ERROR`, `WARNING` to `WARN`, and `FINE` to `DEBUG`. With no SLF4J provider
  on the classpath, the library's warnings are no longer printed to stderr: SLF4J drops them.
  Migration: add an SLF4J provider, such as Logback or `slf4j-simple`, and move any JUL
  configuration for the library's loggers into it. To keep the records in JUL, add
  `org.slf4j:slf4j-jdk14` as the provider. Keep `slf4j-api` and the provider on the same line;
  a 2.x API with a 1.7-era binding such as Logback 1.2 also drops every record.

- Remove `TaskExitObservation.enqueued()`. It returned `waitTime() > 3 ms` under another name. The
  threshold was a library calibration value that could change between releases, and a `true` result
  did not prove that the task sat in an executor queue: the measured wait also includes waiting for
  a sliding-window slot. A dashboard keyed on it could shift without any change in the application.
  Migration: compare `waitTime()` with a threshold you own;
  `observation.waitTime().compareTo(Duration.ofMillis(3)) > 0` returns exactly what
  `observation.enqueued()` returned.

- Collection accessors whose contents are never null now declare Guava immutable types, so the
  signature states that they cannot change. They return the same snapshots as before; no contents,
  ordering, or equality change: `ParRuntime.pars()`, `TaskBatchResult.results()`,
  `TaskBatchResult.unexitedExecutions()`, `TaskBatchResult.terminationKindCounts()`,
  `BatchRaceResult.results()`, `BatchRaceResult.unexitedExecutions()`,
  `BatchRaceResult.winnerIndices()`, `BatchCombinedResult.unexitedExecutions()`,
  `TaskGroupResult.results()`, `TaskGroupResult.members()`,
  `TaskGroupResult.unexitedExecutions()`, and `TaskGroupResult.terminationKindCounts()` return
  `ImmutableList` or `ImmutableMap`; `ExecutorWaitReport.cyclicComponents()` returns
  `ImmutableList<Component>`, and `Component.members()` and `Component.cycle()` return
  `ImmutableList<ImmutableSet<ParId>>`. Accessors whose elements may be null keep `List`:
  `TaskBatchResult.completions()`, `BatchRaceResult.completions()`,
  `TaskBatchResult.valuesOrThrow()`, and `BatchRaceResult.winnerValuesOrThrow()`, because Guava
  immutable collections reject null. Migration: recompile against this release, since the
  return-type change breaks binary compatibility. Assigning a result to `List`, `Map`, or a wider
  type still compiles. Code that names the element type of `Component.members()` or
  `Component.cycle()` as `Set<ParId>` inside a generic type, such as `List<Set<ParId>>` or an
  AssertJ `containsExactly(Collections.singleton(id))`, uses `ImmutableSet<ParId>`
  (`ImmutableSet.of(id)`) instead. Error Prone's `DoNotCall` check now flags mutation calls such
  as `result.results().add(...)` at compile time; they always threw
  `UnsupportedOperationException`.

## [0.5.0] - 2026-11-30

### Added

- Add a per-scope `JoinPolicy`: `BatchOptions.joinPolicy(JoinPolicy)` and
  `GroupStart.joinPolicy(JoinPolicy)` (declared before the first member). `FAIL_FAST` is the
  default and keeps today's behavior. Under `AWAIT_ALL` a failed or directly cancelled member ends
  only itself: its siblings run to completion, a batch's sliding window keeps submitting, and the
  result holds every member's own outcome. The deadline, `cancelOn`, and enclosing-scope
  cancellation still cancel every unfinished member. A declared group combine or
  `mapAndCombine` combine still runs only when every member succeeded, and is otherwise cancelled
  with `ABORTED_BY_FAIL_FAST` once the last member settles. The scope termination and `orThrow()`
  report the first failure in input or declaration order under both policies. Before, a caller
  that wanted every SKU quoted caught the failure inside the element and returned a fallback
  value, which counted as a success and, with a broad `catch`, also swallowed a deadline's
  cancellation; now `BatchOptions.timeout("quotes", timeout).joinPolicy(JoinPolicy.AWAIT_ALL)`
  keeps each failure as `FAILED`. No migration is needed.

- Add `adopt` overloads for statically typed `ListenableScheduledFuture` sources. Error Prone reports
  these calls through `@DoNotCall` with migration guidance; `@Deprecated` also warns callers using
  ordinary Java tooling. Every call throws `UnsupportedOperationException`, including null arguments,
  stale stages, and calls from another thread, without advancing the draft or cancelling the source.
  To adopt a one-shot scheduled result, use a `ListenableFuture`-typed
  reference; periodic scheduled futures are not supported because successful ticks never produce a
  finite member result.

- Add `ContextExecutors` for running Future listeners and callbacks inline with Alibaba
  TransmittableThreadLocal (TTL) context. `directContextExecutor()` returns a reusable direct
  executor that captures the calling context at each `execute` call and restores the thread's entry
  context afterwards, so one instance can be shared across request contexts.
  `registrationContextExecutor()` captures the creating thread's context once and replays it for
  every command, for listeners that must keep their registration context; do not share one instance
  across unrelated requests. No `0.4.1` API is replaced; no migration is needed.

- Add the typed termination API that replaces `TaskOutcome`. `TaskTermination<T>` (`Kind`:
  `SUCCESS`, `FAILED`, `CANCELLED`) describes one task or member and carries only its branch
  payload: the value, a `FailureCause`, or a `CancellationReason`. `ScopeTermination` (same `Kind`
  constants) describes a batch or group and adds `failure()` and `failedTask()`. `FailureCause.Kind`
  distinguishes `USER_CODE_FAILURE` from `SUBMISSION_REJECTED` and keeps the stored throwable in
  `cause()`; `CancellationReason.Kind` distinguishes `CANCELLED_BY_CALLER`,
  `CANCELLED_BY_PARENT_SCOPE`, `DEADLINE_EXCEEDED`, `ABORTED_BY_FAIL_FAST`, and
  `CANCELLED_BY_MEMBER`, with a diagnostic `source()`. Read them through `termination()` on
  `Task` (null while pending), `ImmediateResult`, `TaskExitObservation`, `TaskBatchResult`,
  `TaskGroupResult`, and `BatchCombinedResult`, and through the `failureCause()` and
  `cancellationReason()` shortcuts. `TaskBatchResult.terminationKindCounts()` and
  `TaskGroupResult.terminationKindCounts()` count members by `TaskTermination.Kind`. The
  Breaking changes below list the `0.4.1` reads this API replaces.

### Fixed

- Make the scope termination a function of the frozen results instead of the order in which members
  settled. When two batch elements failed and the later-indexed one settled first,
  `TaskBatchResult.termination()` named that element's failure while `orThrow()` and
  `failedTaskResult()` selected the first in input order; a group kept its failed task name and its
  primary termination in two separate first-writer slots that could name different members. Now a
  recorded failure always outranks a cancellation, and the first failure in input order (a batch) or
  declaration order (a group's members, then its combine) names the scope, `failedTaskName()`,
  `failedTaskResult()`, and `orThrow()` alike. A group or batch whose deadline, caller, or parent
  cancellation committed before a racing member failure now reports `FAILED` with that failure
  instead of the cancellation. With no failure, a group still reports `CANCELLED_BY_MEMBER` for a
  directly cancelled member (the first in declaration order) and `CANCELLED_BY_CALLER` for its own
  caller's cancellation. No migration is needed; code that branched on a cancelled scope while
  `orThrow()` threw a failure now sees `FAILED`.
- Reject a periodic `RunnableScheduledFuture` immediately through every general `adopt` overload
  instead of registering a member that cannot settle successfully and waiting for the group deadline.
  Rejection leaves the draft unchanged and the source caller-owned; non-periodic scheduled sources
  remain adoptable through a `ListenableFuture`-typed reference. Arbitrary wrappers can hide
  periodicity, so periodic work must remain application-owned with each tick structured as its own
  group.
- Route the `ParRuntime` registration warnings (opaque executor and TTL-wrapper diagnostics) through the guarded announcements delivery like every other log station: a user JUL handler that throws can no longer alter what `build()` observes, and the warnings are delivered on the runtime's announcements executor instead of the registering thread.

### Build

- Build the library from a Maven reactor: the sources move to the `core/` module, and a new
  `io.github.monadrome:parallel-in-scope-parent` POM artifact is the reactor parent. The library's
  coordinates, `io.github.monadrome:parallel-in-scope`, are unchanged, so dependency declarations
  need no change.
- Move `blocking-queues` development to the standalone [blocking-queues](https://github.com/monadrome/blocking-queues) repository and consume `io.github.monadrome:blocking-queues:0.1.0` as an external dependency. Queue sources, tests, and the draining-close contract now live there; this repository's reactor is back to the core module alone (ADR 0015).

### Breaking changes

- Remove the process-wide installation slot: `ParRuntime.installGlobal(ParRuntime)` and
  `ParRuntime.global()` are deleted, and `close()` no longer releases a slot. Nothing in the
  library read the slot; it was a service locator that applications can hold themselves, and
  keeping it inside `ParRuntime` tied every `close()` to static state and needed its own
  closed-instance and install-versus-close race handling. Migration: keep the runtime built at
  bootstrap in an application-owned field (for example `static final ParRuntime RUNTIME`) or,
  preferably, pass the runtime or the needed `Par` entries to each component; replace
  `ParRuntime.global()` with a read of that field.

- Remove thread-pool starvation observation: `ParRuntime.openThreadPoolStarvationObservation(Duration)`,
  `ThreadPoolStarvationObservationScope`, `ThreadPoolStarvationReport` with its `Status` and
  `Evidence`, and `ParRuntimeSnapshot.activeObservations()` are deleted, and the runtime no longer
  starts a `ParRuntime-starvation-*` sampling thread. The scope only sampled pool-wide
  `ThreadPoolExecutor` counters for work submitted directly to a registered pool, which executor
  metrics (Micrometer's `ExecutorServiceMetrics`, JMX, or an APM agent) already export continuously
  and with alerting; its report appeared only at scope close, needed a separate control thread, and
  an open scope kept the runtime's services alive after `close()` and held `inFlight()` and
  `awaitQuiescence(Duration)` until it closed. Migration:
  delete the observation try-with-resources block and its report handling, and watch the registered
  pools' pool size, active count, queue depth, and completed task count in your metrics stack
  instead; delete reads of `snapshot().activeObservations()`. `ParRuntime.inFlight()` and
  `awaitQuiescence(Duration)` now cover only admissions, undrained runs, and execution exit.
  `executorWaitReport()` is unchanged and still reports waits-for cycles among work admitted through
  the library.
- Remove `TaskType` and workload-fit screening (ADR 0016). The declaration never changed
  execution, so only compilation is affected: delete `.taskType(...)` calls on `BatchOptions` and
  `TaskOptions`, replace `ParRuntime.Builder.register(id, executor, TaskType.X)` with
  `register(id, executor)`, and delete reads of `Par.taskType()`, `BatchOptions.taskType()`,
  `TaskOptions.taskType()`, and `ParRuntime.workloadFitReport()` together with uses of
  `WorkloadFitReport`. The submission-time mismatch records and the low-CPU `WARNING`/`INFO`
  records are no longer logged. To keep a pool-purpose check, accept an application type that
  wraps the intended `Par`; to find blocking calls on compute threads, run a blocking-call detector
  in tests. `rejectEnqueue` and its inert-refusal warning are unchanged.
- Replace the enum-keyed `ImmediateResult` construction and fold with the typed termination API.
  `ImmediateResult.failed(TaskOutcome, Throwable)` and the four-handler `ImmediateResult.fold` are
  removed in favor of the `failed(FailureCause)` and `cancelled(CancellationReason, failure)`
  factories and the three-handler fold (`onSuccess`, `onFailure(FailureCause)`,
  `onCancelled(CancellationReason)`). Migrate
  `fold(onValue, onUserFailure, onSubmissionFailure, (outcome, failure) -> ...)` to
  `fold(onValue, cause -> cause.submissionRejected() ? ... : ..., reason -> ...)`, reading the
  stored throwable from `cause.cause()` or `failure()`. A termination does not report whether user
  code ran, so code whose side effects matter tracks them itself and confirms execution exit before
  compensating. Diagnostic strings (`reportString()`, `toString()`) spell the same facts in the new
  vocabulary (`SUCCESS`/`FAILED`/`CANCELLED`, `termination=...`), and the DiscardPolicy registration
  diagnostic names `SUBMISSION_REJECTED` instead of `SUBMISSION_FAILURE`.
- Remove `TaskOutcome` and rename the exit-observation vocabulary without compatibility aliases.
  Replace each `outcome()` read on `Task`, `ImmediateResult`, `TaskCompletion`, and
  `TaskGroupResult` with `termination()`, and branch on its `kind()`, then on
  `failureCause().kind()` or `cancellationReason().kind()`. `TaskCompletion<T>` becomes
  `TaskExitObservation<T>` and `TaskBatchResult.completions()` returns it; a member's exit
  observation carries the same termination as its frozen result. `outcomeCounts()` on
  `TaskBatchResult` and `TaskGroupResult` becomes `terminationKindCounts()`, keyed by
  `TaskTermination.Kind` instead of `TaskOutcome`. `ImmediateResult.asFuture()` keeps its name. Use
  `executionExitConfirmed()` before releasing resources shared with direct executions.
- Rename `SmartBlockingQueue` to `SubmissionAwareBlockingQueue` and `VariableLinkedBlockingQueue` to `ResizableBlockingQueue`. The queue admission, dynamic-capacity, and `DrainingBlockingQueue` contracts are unchanged. `DrainingBlockingQueue` and `ResizableBlockingQueue` now ship from `io.github.monadrome:blocking-queues` in `io.github.monadrome.queues`; add the `io.github.monadrome:blocking-queues:0.1.0` dependency when using either standalone queue and update imports. `SubmissionAwareBlockingQueue` remains in `parallel-in-scope`.
- Replace recursive TaskGroup `Tuple2` member values with keyed `GroupValues`; `TaskGroupResult<V,R>` becomes `TaskGroupResult<R>`, and `typedValues()` plus tuple-input combines are removed. Read members with `GroupValues.valueOf(TaskKey)` for compile-time type safety, or `valueAt(int)`/`valueOf(String)` for dynamic access; terminal combines use `combineValues`. The declaration stages lose the member-value type parameter: `GroupStep<V>` becomes `GroupStep` and `CombinedGroupStep<V,R>` becomes `CombinedGroupStep<R>`, so drop the first type argument from any variable or parameter declared with either type.
- Replace the `TaskId<K>` phantom kind tags with a closed `TaskId` hierarchy: `TaskId<TaskUnit>` becomes `TaskId.Unit`, `TaskId<TaskGroupRun>` becomes `TaskId.GroupRun`, and the `TaskUnit` and `TaskGroupRun` marker interfaces are removed. The runtime class now carries the identity kind; factory calls, equality semantics (kind plus label), and the `unit-7` / `group-3` rendering are unchanged.
- Remove the `scopeTermination()` alias from `TaskBatchResult`, `TaskGroupResult`, and
  `BatchCombinedResult`. It appeared only in 0.5.0 snapshots, never in 0.4.1, and returned the
  same value as `termination()`. Migration: call `termination()`.

### Changed

- Align the library's diagnostic strings with Guava's `ListenableFuture` rendering philosophy. Future views now render Guava's identity-bearing envelope: the internal execution and adopted-member futures name their task or member and phase hint while pending (the race-safe `pendingToString()` hook), `ImmediateResult.asFuture()` renders `ImmediateResult.AsFuture@identityHash[status=...]` with the always-terminal success or failure branch instead of the Guava delegate's full value, a task future renders `Task@identityHash[status=..., execution=..., task='name']`, with the live execution state omitted for a view with no direct execution, without the clock-dependent remaining budget and redoes the terminal branch when a completion lands mid-render, and the read-only completion and group-values views render their own `ReadOnlyView@identityHash[status=...]` envelope instead of their sink's. A success value renders as `SimpleClassName@identityHash` ("null" when null, "this future" for self-reference) in `ImmediateResult` and `TaskTermination`; a failure renders as its type only in `ImmediateResult`, `FailureCause`, `Task`, and batch reports, so logging a result can neither run user rendering code nor copy a throwable message that may carry credentials. Aggregate diagnostics print counts instead of contents: `GroupValues` prints its member count, and `ExecutorWaitReport` its component count (a wait cycle component its member, cycle, and witness counts), with details still available through the existing accessors. These formats remain diagnostic and are not a parsing contract.


## [0.4.1] - 2026-11-07

- Fix Guava null-check convention violations in the execution kernel.
- Correct race-claim verification metadata for observation publication and adopted-member settlement ordering.
- Document the Java 8-compatible Spring 5.3.39 integration dependency exception for the unavailable upstream security fixes.

## [0.4.0] - 2026-11-07

### Breaking changes

- Change the earlier 0.4 development `ImmediateResult.fold` from three handlers to four:
  `onValue`, `onUserFailure`, `onSubmissionFailure`, and `onCancelled`; the three-argument overload
  is removed. See the [0.4 migration guide](docs/en/migration-v0.4.md).

- Remove `ResourceCloser` and the closer-taking `adopt` overloads from the earlier 0.4 development API.
  Adopted futures keep structured cancellation, deadlines, attribution, and frozen results, but the group no longer
  closes their values. Manage intermediate resources in a `ClosingFuture` pipeline or by the value's recipient;
  source settlement does not wait for an external pipeline's asynchronous close. See the 0.4 migration guide.

- Rename the task-execution terms to execution and execution exit, with no aliases: `awaitBodyCompletion` to `awaitExecutionExit`, `bodyCompletionConfirmed` to `executionExitConfirmed`, `unfinishedBodies` to `unexitedExecutions`, `unexitedBodySignals` to `unexitedExecutionSignals`, workload-fit `bodies`, `unattributedBodies`, and `unmeasuredBodies` to `executions`, `unattributedExecutions`, and `unmeasuredExecutions`, and `CombineBody` to `Combiner`. Behaviour is unchanged. See [migration-v0.4](docs/en/migration-v0.4.md#execution-exit-terminology).
- Replace request-scoped task-graph observation with an always-on, runtime-level executor wait
  graph. Every nested synchronous call — `map`, `mapAndCombine`, or `runAll` made inside a task
  execution — records which registered executor waits for which starvation-prone executor; no scope or
  switch is needed, and waits from unrelated requests now combine, so the classic cross-request
  cycle (one request waiting from pool A on B, another from B on A) is visible. Read the state with
  the new `ParRuntime.executorWaitReport()`, whose `ExecutorWaitReport.cyclicComponents()` lists
  cyclic strongly connected components with members, one concrete cycle, and witnesses, each
  executor given as all of its registered `ParId`s. When waits first form a cycle, one JUL `WARNING`
  per component is logged from a runtime-owned thread, never from the submitting one. Remove
  `TaskGraphObservationScope` (including the static `hasExecutorCycle()` / `hasExecutorSelfLoop()`
  queries, which ignored the policy and read `false` after close), `TaskGraphReport`,
  `ParRuntimeDeadlockPolicy`, `ParRuntime.openTaskGraphObservation()`, `ParRuntime.deadlockPolicy()`,
  and `ParRuntime.Builder.deadlockPolicy(...)`. There is no per-request verdict; run code against a
  dedicated `ParRuntime` to isolate one.
- Make `CancellationToken` and its nested `State` package-private. No public member ever accepted or
  returned a token, so a token built by application code was connected to no library work: its
  deadline never fired, because the public constructors carried no deadline scheduler, and
  `cancel()` stopped nothing. Bound execution with `BatchOptions.timeout`, `TaskOptions.timeout`, or
  `ParRuntime.group(name, timeout)`; read attribution from `TaskOutcome`; observe cancellation and
  the remaining budget inside an execution with `Checkpoints.checkpoint()` and `Checkpoints.remaining()`.
- Make `TaskType` an optional diagnostic declaration that never changes execution. Replace
  `IO_BOUND`, `CPU_BOUND`, and `MIXED` with `COMPUTE`, `BLOCKING`, and `UNKNOWN`; the default on
  `BatchOptions` and `TaskOptions` is `UNKNOWN`. A `CPU_BOUND` unit used to make a
  `SmartBlockingQueue` refuse it, so a label added to describe the work changed where it ran;
  `SmartBlockingQueue.offer` now refuses only on `rejectEnqueue`. Write
  `taskType(TaskType.COMPUTE).rejectEnqueue(true)` where the refusal was intended. The terminal
  combine of `mapAndCombine` no longer inherits the batch's type, and the inert-refusal warning now
  names only `rejectEnqueue`. See the 0.4 migration guide.
- Remove `Checkpoints.checkRunnable`, `Checkpoints.checkSupplier`, `Checkpoints.checkpoint(String,
  boolean)`, and `Checkpoints.sleep(long)`. The first two turned a user exception type into a
  `CancellationException` while the outcome stayed `USER_FAILURE`; handle that exception as a
  business failure, or call `Checkpoints.checkpoint()` where the execution should stop. Replace
  `checkpoint(name, lean)` with `checkpoint()` and `sleep(millis)` with
  `checkSleep(millis, TimeUnit.MILLISECONDS)`. See the 0.4 migration guide.

### Features

- Declare the work an entry carries with `ParRuntime.Builder.register(ParId, ExecutorService,
  TaskType)` and read it with `Par.taskType()`. At admission, a unit whose declared type disagrees
  with its entry's is logged once per entry and unit name, as `WARNING` for a `BLOCKING` unit on a
  `COMPUTE` entry and `INFO` for the reverse. The runtime remembers at most 1024 pairs and then logs
  one summary instead of further new pairs.
- Screen workload fit all the time with the new `ParRuntime.workloadFitReport()`. The runtime times
  the executions admitted through an entry or unit declared `COMPUTE`, comparing thread CPU time with
  execution time, and judges each entry in epochs of ten seconds of execution time. The first epoch
  with CPU use below half sets `ParMeasurement.issue()` and logs one `WARNING`: a screening lead for
  blocking work in a compute pool, including work whose author did not know it blocks. Judging the
  entry rather than each unit catches blocking spread over many small units. Units are attributed up
  to 256 per entry, and a unit declared `COMPUTE` is judged for suspected declaration drift. Counts
  are cumulative; an execution whose entry and unit are both undeclared or blocking is never timed, and
  direct executor work is never measured.

- Add scope-level request cancellation through `BatchOptions.cancelOn(ListenableFuture<?>)` and
  `GroupStart.cancelOn(ListenableFuture<?>)`. Any completion of the caller-owned source cancels the
  whole batch or group, including `mapAndCombine`, and interrupts running executions like a deadline or
  fail-fast does: every framework cancellation interrupts, and there is no non-interrupting variant.
  Preserve first-wins attribution (`GROUP_CANCELLED` when the source wins), never finish the source,
  register only after successful preparation immediately before binding, and sever the execution
  link on terminal completion.
  Empty batches and groups do not register. `TaskOptions` intentionally has no member-level variant.
- Adopt futures already in flight as group members with `GroupStart.adopt` / `GroupStep.adopt`.
  The group owns each adopted `ListenableFuture` from `runAll()` on: fail-fast, deadlines,
  `cancelOn`, and enclosing cancellation cancel it with `cancel(true)`, and a `runAll()`
  that fails admission cancels it (a stale-stage or thread-confinement rejection leaves it
  untouched). Values enter ordinary combines and frozen results; their resource lifetime stays with
  the source's own pipeline or the value's recipient. `executionExitConfirmed()` confirms that adopted
  futures settled, not that an external pipeline's asynchronous close finished. An optional producer
  `Par` puts nested waits on adopted futures into `executorWaitReport()`.

- Add opt-in `ParRuntime.openThreadPoolStarvationObservation(Duration)` for direct work submitted
  outside the structured task graph. `ThreadPoolStarvationReport` distinguishes clean observation,
  potential starvation, sampling failure, and insufficient executor visibility, with immutable
  per-pool evidence. Sampling uses an independent daemon scheduler, a minimum 10 millisecond
  interval, and fixed-delay scheduling; it only observes registered physical `ThreadPoolExecutor`
  counters and never wraps or changes user tasks.
  Rename evidence `stagnantSamples()` to `stagnantIntervals()` to count qualifying sample pairs;
  evidence remains sticky for the observation window. Reports also
  expose `samplingInterval()`, `SAMPLING_FAILED`, and `failureMessage()`. Open observations are included in
  `ParRuntime.inFlight()` and `ParRuntimeSnapshot.activeObservations()` until their reports publish,
  so runtime shutdown cannot retire either framework scheduler early.

- Add `TaskKey<T>.named(name)` for typed group declarations and result lookup.
  `par(key, par, [options,] taskCode)` and `combine(key, par, [options,] taskCode)` bind the execution to
  the key's type; `GroupValues.valueOf(key)` reads members, and `TaskGroupResult.resultOf(key)`
  reads member or terminal results. Keys use object identity and may be reused across runs.
  `combineValues(key, par, [options,] taskCode)` receives a `GroupValues` view for keyed input access
  through the existing prepared terminal. Names stay unique; types are checked only at compile time.
  Remove string-plus-`Class`/`TypeToken` declarations, typed name/position lookup overloads,
  `typeAt`/`typeOf`, and raw-class result validation. Migrate declarations and typed reads to
  the same key object; generic results need no runtime token. Dynamic name/position lookups
  remain untyped, and tuple combines remain supported. Raw types and unchecked casts are the
  caller's responsibility. Literal-null one-argument
  `valueOf(null)` / `resultOf(null)` calls now require a `String` or `TaskKey` cast to disambiguate.

- Batch aggregate reads follow the group rule. `TaskBatchResult.valuesOrThrow()` and
  `BatchCombinedResult.terminalValueOrThrow()` no longer declare `ExecutionException`: they pass
  through a new `orThrow()` on both types, which rethrows the selected recorded failure as-is when
  unchecked and wraps it in `CompletionException` when checked. `terminalValueOrThrow()` now checks
  element failures first, so an element's business exception is no longer reported as the combine's
  `FAIL_FAST` cancellation. `TaskBatchResult.BatchReport` and `report()` are removed in favor of
  `outcomeCounts()` and `failedTaskResult()`, matching `TaskGroupResult`. Nested batch reads inside a
  batch execution no longer need a try/catch.

- Add `ImmediateResult.successful()` and four-way `fold(onValue, onUserFailure, onSubmissionFailure,
  onCancelled)`, a consumer that branches on the outcome: user-code and submission failures are
  distinct, while cancellation-shaped outcomes reach `onCancelled`.

- Remove `TaskCompletion.succeeded/failed` (a completion is a library-produced observation that no
  public method accepts) and `SmartBlockingQueue.create(int)` (it returned a `SynchronousQueue` for
  non-positive capacity while the constructor rejects it). See the 0.4 migration guide.

### Changed

- Stop warning when an execution acknowledges a cancellation that already settled its task. An execution that
  exits through a `Checkpoints` call that read the committed cancellation, or through a raw JDK
  blocking call woken by the engine's cancellation interrupt on that run, is now logged as
  `failed after cancellation` at `FINE` instead of `WARNING`; the decision reads where the
  exception came from, never its type. Every other late failure, including one that carries a
  suppressed `close()` failure, an `InterruptedException` the engine did not cause, and a
  `CancellationException` built by user code, is still a `WARNING`. A `Checkpoints` adapter
  interrupted while the scope is not cancelled still throws an unmarked `LeanCancellationException`
  and the outcome stays `USER_FAILURE`. Monitors that counted these warnings should read
  `outcomeCounts()` instead.

### Fixed

- Snapshot nonempty batch inputs with `ImmutableList.copyOf` in both `map` and `mapAndCombine`,
  avoiding quadratic indexed traversal of sequential lists. Null input elements now fail before
  any task runs; successful null results and the existing empty-input rules are unchanged.
- Wait for batch observation publication without collecting its values on the synchronous exit.
  The internal full observation-list view is initialized only when requested, remains shared and
  read-only, and does not change settle attribution, missing frozen observations, or cleanup budgets.

- Deliver the once-per-`Par` inert `rejectEnqueue` warning from a runtime-owned thread instead of the
  submitting thread. A log handler that threw used to fail the submission before any execution ran, and
  one that blocked delayed it; a failing handler or a delivery that cannot start now only loses the
  message. The new `TaskType` mismatch warnings are delivered the same way.
- An explicit timeout too large for the clock range — `ChronoUnit.FOREVER`,
  `Duration.ofSeconds(Long.MAX_VALUE)`, or any duration whose deadline overflows — no longer
  resolves to the internal no-deadline sentinel. It resolves to the latest representable deadline,
  so the deadline timer is armed and, without `closeGrace`, `map` and `runAll` wait for cancelled
  executions to exit within the remaining deadline, exactly as a 200-year timeout does; before, such a
  scope returned after fail-fast without waiting and reported the executions as unfinished. Any positive
  timeout is still accepted. Callers who want cancel-without-waiting set `closeGrace(Duration.ZERO)`.
  `Checkpoints.remaining()` in such a scope reads a large finite budget instead of
  `Duration.ofNanos(Long.MAX_VALUE)`.
- Make the never-started batch observation test wait for its blocking task to
  enter before cancellation, avoiding a scheduling race in release verification.

### Build

- Add Error Prone contract annotations to the API: immutable option withers, the
  `ParRuntime.group(String, Duration)` / `groupInheriting(String)` entries, and one-shot group
  stages require their return values, while `orThrow()` remains valid as a standalone failure check.
  Dropping a group entry's return value declares nothing and runs no group. `ParRuntime.Builder.build()`
  and starvation-observation scopes carry `@MustBeClosed`; downstream Error Prone users should close
  these resources with try-with-resources. Add lock ownership, immutability, and test-visibility
  annotations without changing runtime behavior. See the v0.4 migration guide.
- Start the `0.4.0-SNAPSHOT` development line on `dev/v0.4.0`, preserving the
  previous snapshot publication gate and library/demo verification steps.

## [0.3.0] - 2026-10-15

### Breaking changes
- Remove automatic purge, `ParRuntimePurgePolicy`, `Builder.purgePolicy(...)`, and all purge policy,
  enablement, and threshold accessors/mutators from `ParRuntime`. Executor owners perform needed
  queue cleanup with JDK `ThreadPoolExecutor.purge()`; cancellation can leave entries occupying
  bounded capacity until removed. The original implementation, tests, configuration, and docs are
  preserved on `dev/experimental`. No compatibility shells; see the v0.3 migration guides.
- Rename the application-level execution owner from `GlobalPar` to `ParRuntime`: the type is not
  inherently global (multiple explicit instances, including short-lived ones in tests, are valid) and
  it is an active, closeable runtime that owns the framework's scheduling services and tracks
  in-flight work. `GlobalParDeadlockPolicy` becomes
  `ParRuntimeDeadlockPolicy`; `Par.globalPar()` becomes `Par.runtime()`, and
  the package-private `Par.runtime()` accessor it collided with becomes `Par.executorRuntime()`.
  `ParRuntime.installGlobal(...)` and `ParRuntime.global()` keep their names because `Global` there
  describes the optional installation mode rather than the type. No compatibility aliases.

- Redesign groups as single-use, creating-thread fluent declarations: `group(...).par(...)[.combine(...)].runAll()` returns `TaskGroupResult<V,R>`. Declaration starts no deadline, timer, TTL capture, or executor work. Member shapes remain left-nested `Tuple2`; `Class`/`TypeToken` declarations and exact typed lookups remain. Read member values with `valuesOrThrow()` and combine values with `terminalValueOrThrow()`; query terminal containers with `resultOf`/`resultAt` (see `design/synchronous-scope-exit.md`).
- Remove the task-group structure and binding types without compatibility aliases (see `design/group-one-shot-api-refactor-codex.md` §3): `TaskGroupDefinition` (with its nested `Builder` / `Member<T>` / `TaskDefinition` / `CombineDefinition` and their `tasks()` / `combine()` accessors), `TaskGroup.Bindings`, `TaskGroup.CombineContext`, and `ParRuntime.defineGroup*` / `submitGroup`. `TaskKey` is replaced by member names and declaration positions, `CombineFunction` by the top-level `CombineBody<V, R>`, and `CompletedTaskValues` by `GroupValues`; `TaskGroupListener` is still replaced by processing the returned TaskGroupResult, and `TaskGroupOptions`' timeout choice now moves to the `group*` entry points with `closeGrace` on `GroupStart`. `TaskGroupDefinition.builder(options)` is replaced by the owner-bound `group*` calls, `buildWithCombiner` by the chain-tail `combine(...)`, and `TaskGroup.submit(global, definition)` by `global.group(...).par(...)[.combine(...)].runAll()`. `ParName` survives as the renamed value type `ParId` — see the next bullet. Six new public types back the chain: `GroupStart`, `GroupStep`, `CombinedGroupStep`, `CombineBody`, `GroupValues`, and `Tuple2`.
- Remove TaskListener and all runtime registration APIs. Final observations are returned as frozen TaskCompletion data through batch `completions()` and group `members()`/`terminal()`. End times are final; after bounded cleanup, unavailable observations remain explicitly absent rather than pending business futures.
- Remove the `DeadlockDetectionListener` SPI — the interface, its nested `DeadlockDetectionEvent`, `ParRuntimeDeadlockPolicy.Builder.listener(...)`, and `ParRuntimeDeadlockPolicy.listeners()` — so graph detection results are no longer pushed to a runtime-global listener list. `ParRuntimeDeadlockPolicy` keeps `enabled()` / `Builder.enabled(boolean)` as the independent switch for close-time detection. The result moves onto the request scope: `TaskGraphObservationScope.reportFuture()` publishes an immutable `TaskGraphReport` computed once from the single graph snapshot frozen at `close()`, whose `status()` distinguishes `DISABLED`, `NO_ISSUE`, and `ISSUE` — the three outcomes a missing listener callback could not separate. A detection failure ends the future in failure with a JUL warning instead of being silently swallowed; the positive-report JUL `WARNING` keeps its title, and its fields follow the report's `toString()` (see the task-graph entry below). The future is read-only (`cancel(...)` returns `false`), every normally returning `close()` guarantees it is done, concurrent closers wait for that publication, and a callback registered after close still receives the report. Detection accessors rename to the bare style: `hasExecutorCycle()` → `executorCycle()`, `hasExecutorSelfLoop()` → `executorSelfLoop()`, `hasAnyIssue()` → `anyIssue()`; the task-level pair is removed (see the task-graph entry below), and the scope's static `hasExecutorCycle()` / `hasExecutorSelfLoop()` queries are unchanged.
- Rename `ParName` to `ParId` at every naming endpoint: `ParRuntime.Builder.register(ParId, ExecutorService)` still returns `Builder`, and `defaultPar(ParId)`, `parTaskListener(ParId, TaskListener)`, `ParRuntime.par` / `find` / `taskListenersFor(ParId)` take the value type; `ParRuntime.pars()` returns `Map<ParId, Par>` and `Par.id()` returns `ParId`, replacing `Par.name()`. A `ParId` stays a composition-root lookup key and diagnostic label, never a resource identity — deadlock detection remains keyed on `ExecutorIdentity` by object reference. Null/blank validation stays in `ParId.of` (`NullPointerException` / `IllegalArgumentException`), and a well-formed id still says nothing about whether it is registered (`Builder.build()` / `par(ParId)` reject unknown ids).
- TaskGroupListener is replaced by ordinary processing of the synchronous TaskGroupResult; callbacks on completed values may use `ImmediateResult.asFuture()` with a consumer-owned executor.
- Group declaration rejects foreign Pars, duplicate names, primitive/unresolved tokens, stale stages and cross-thread draft use. `runAll()` rejects closed-runtime admission and missing inherited deadlines; lookup rejects unknown names, out-of-range positions and non-exact TypeTokens. Runtime/member/combine failures return as terminal data. A combine failure also fails aggregate member values; individual successful member results stay readable.
- Execution entries now own result waiting and bounded cleanup. `map`/`runAll` deliberately ignore interruption during waits and restore the flag; caller interruption does not request cancellation. Deadline, fail-fast and ancestor propagation remain effective. `closeGrace` bounds post-convergence cleanup (remaining deadline when unset), with frozen `bodyCompletionConfirmed()` and `unfinishedBodies()` diagnostics. Confirmation covers direct tasks/combine only, not nested descendants; shared resources require confirming all users.
- TaskBatchResult is terminal data and no longer AutoCloseable; TaskGroup and TaskFuture become package-private, Par.submit is removed from the public API, and submitAll/valuesFuture/terminalFuture/completionFuture/cancellation handles are replaced by synchronous runAll and ImmediateResult. Single Callable tasks migrate to single-member groups; no public asynchronous compatibility variants.
- `ParRuntime.awaitQuiescence(Duration)` now also waits for task-body exit, not just future drain: a task cancelled while running completes its future immediately but may still be executing user code, and quiescence means both.
- `Checkpoints.checkpoint(String, boolean)` no longer fails open: a name that does not match the current scoped task — or a call outside any scoped task — throws `IllegalStateException` instead of silently skipping the cancellation check. The new no-argument `Checkpoints.checkpoint()` is the primary form and needs no name.
- Executor rejection no longer runs user code. `TaskType.CPU_BOUND` used to be both the default task type and an implicit "run inline on rejection" rule, so every task that declared no type silently ran on the submitting thread when its executor rejected it. A rejected task now always fails with `SUBMISSION_FAILURE` and its body never runs. Running rejected work on the submitting thread remains available as the executor's own contract — a `ThreadPoolExecutor` configured with `CallerRunsPolicy`, or `MoreExecutors.newDirectExecutorService()` — declared once where the executor is built, not per submission. `TaskType` no longer affects the rejection path at all; it only selects whether `SmartBlockingQueue` refuses to enqueue a task.
- An element body that runs on the submitting thread can no longer signal that thread by interrupt. The library now clears the interrupt flag when a prepared task starts running and restores the entry state when it stops, so a body's own restored flag no longer escapes onto the caller's thread or the library's submitter thread. The accepted cost is that an interrupt genuinely aimed at a caller thread is dropped while that thread runs a body inline: a single flag cannot distinguish that case from the body's own restore or from the library's cancellation interrupt, and dropping keeps the inline path consistent with the pooled path, where a body's restored flag is cleared before the next task. No public signature changes; the behaviour does. See [borrowed-thread isolation](design/interruption-contract.md#borrowed-thread-isolation).
- `CancellationToken` is now `final` and its `bind(...)` is package-private: the token carries the library's attribution truth, so subclassing and external binding are no longer possible.
- Running Task/TaskFuture/TaskGroup types are package-private; only terminal result data is public.
- `Par.map` now takes any `Collection` of elements instead of only `List` (non-`List` inputs are snapshotted on entry).
- `TaskBatchResult.BatchReport.stateCounts()` is no longer `@Nullable` (the `null` case was unreachable), and the `BatchReport` constructor is package-private.
- Nullability annotations migrate to JSpecify: `javax.annotation.Nullable` (JSR-305) and
  `org.checkerframework.checker.nullness.qual.Nullable` are replaced by a single
  `org.jspecify.annotations.Nullable` (TYPE_USE), and package-level `@NullMarked` replaces
  `@ParametersAreNonnullByDefault`. The `jspecify` artifact becomes a compile-scope dependency,
  and the library build enforces the annotations with NullAway (Error Prone) at compile time.
  The group value views are annotated `@Nullable` where a member value may be null:
  `GroupValues.typedValues()`, `valueAt(...)`, and `valueOf(...)`, plus the assembled value a
  terminal `CombineBody` receives.
- `ParRuntime.installGlobal` is symmetric with the instance lifecycle: `close()` on the installed instance releases the global slot so a restarted context may install again.
- Registering a `ThreadPoolExecutor` whose rejection handler is `DiscardPolicy` or `DiscardOldestPolicy` now fails `ParRuntime.Builder.build()` with `IllegalArgumentException` naming the `Par`, the pool class, and the policy. Both policies accept a task and then drop it: `execute()` neither runs it nor throws, so the prepared future never reached a terminal state and a batch or group submitted to that pool waited forever without an exception. `AbortPolicy` (an ordinary rejection, reported as `SUBMISSION_FAILURE`) and `CallerRunsPolicy` (the task runs inline) are unaffected. The guard reads the handler of a directly registered `ThreadPoolExecutor` once, at build time, so a handler installed after `build()`, a custom discarding handler, and an executor the library cannot see through remain the caller's `Executor` contract (`design/extension-and-wrapping.md` L8).
- `queue.VariableLinkedBlockingQueue` no longer implements `Serializable`. Its sentinel-linked node chain meant a deserialized instance read as an empty queue and then failed with `NullPointerException` on first use, so the declaration promised a capability the class could not deliver; `DrainingBlockingQueue` never declared it. Serialize the elements and refill a fresh queue instead of serializing the queue.
- `BatchOptions.parallelism` is explicit where it used to be a sentinel: the default is now `Integer.MAX_VALUE` (the old `-1` meant the same thing — resolution caps the request by the task count, so a default batch submits every element at once), and `parallelism(int)` rejects zero or negative with `IllegalArgumentException` instead of silently resolving them to "one worker per task".
- Rebuild the task graph on the Guava `common.graph` model (see `design/task-graph.md`) and detect deadlocks only on its executor projection. A node is one task unit — a batch, a group member, or a combine — that describes only itself; who waits for whom is held by the graph alone, as `FORK` (the caller blocks until the unit finishes) or `JOIN` (a combine consumes its inputs) edges, and each admission records its units and edges as one atomic fragment. Every admission creates new units, so the task graph is acyclic by construction and its cycle and self-loop flags were always `false` in production: remove `TaskGraphObservationScope.hasTaskCycle()` and `hasSelfLoop()` (use `hasExecutorCycle()` / `hasExecutorSelfLoop()`; re-entry onto a pool is an executor self-loop) and the unreleased `TaskGraphReport.taskCycle()` / `selfLoop()` (use `status()` or `executorCycle()` / `executorSelfLoop()`). `ISSUE` now means exactly an executor wait cycle; `taskEdges()` and `executorEdges()` render only the waits on that cycle and the units behind them instead of the whole request graph, and the report's `toString()` — the positive-report JUL `WARNING` text — drops the two task-level fields. Top-level units are plain nodes without predecessors instead of children of an invented `root` node, and executors are keyed only by identity, so a `ParId` label never takes part in detection.

- Task unit and task-group identities are typed values instead of `String`. A `TaskCompletion` snapshot used to carry both identity spaces in one `unitId()` field — a real task reported `"unit-N"` while a group's own completion summary reported `"group-N"` through the same accessor — so the two were interchangeable wherever a `String` was accepted. The new `TaskId<K>` is an immutable value whose phantom kind parameter separates them: `TaskId<TaskUnit>` names a task unit, `TaskId<TaskGroupRun>` names one group run, neither converts to the other, and equality covers the kind as well as the label so `TaskId.unit("1")` never equals `TaskId.group("1")`. `TaskUnit` and `TaskGroupRun` are the new public phantom tags. `TaskCompletion.unitId()` becomes `@Nullable TaskId<TaskUnit>`, null where no unit backs the record — a group's summary, which now carries the new `TaskCompletion.groupId()` (`@Nullable TaskId<TaskGroupRun>`), and a derived view, which used to report its task name in that field. `TaskCompletion.succeeded(...)` / `failed(...)` take `TaskId<TaskUnit>`, minted with `TaskId.unit("label")`; `TaskGroupResult.groupId()` returns `TaskId<TaskGroupRun>`. Rendering is unchanged (`unit-7`, `group-3`).

- Remove `TaskGroupResult.memberCount()`. Use `results().size()` to count all members.
  `members().size()` counts only the final observations available at return.

### Internal changes

- Remove the package-private `ActionGate` and `BlockingRisk` types. Purge scheduling
  already coalesced maintenance, and `ExecutorRuntime.starvationProne()` had replaced
  the unused risk classification.
- Remove the package-private `timerService()` accessor during the transition from
  `GlobalPar` to `ParRuntime`. Deadline handling uses `timeoutScheduler()`.
- Drop the experimental executor tags added during 0.3 development. The tags
  never affected scheduling or executor identity and require no migration from 0.2.

### Features

- Add `ParRuntime.snapshot()`: a read-only diagnostic sample of the shutdown/drain state (`closed`, active admissions, undrained batches, unexited body signals) for explaining an incomplete `awaitQuiescence`. The counters are sampled independently; the snapshot is not linearizable and does not replace the quiescence wait.
- Add `TaskGroupResult.failedTaskResult()`: the recorded failure's `ImmediateResult`, resolving member names and the terminal combine alike, so callers no longer branch on `failedTaskName()` versus `terminalResult()`. Empty when no task recorded a failure.
- Add `Par.mapAndCombine`: a finite batch with one prepared terminal combine — `CombineBody<List<@Nullable E>, C>` over the element values — submitted to its own Par exactly once and only after every element succeeded. The combine is prepared and bound with the batch on the calling thread (shared deadline, TTL capture, cancellation lifecycle), so the batch token cannot report success before the combine settles; an element failure, cancellation, or deadline leaves the combine unrun and terminal with the batch's attribution, and a rejected combine handoff records `SUBMISSION_FAILURE`. The frozen `BatchCombinedResult<E, C>` carries the full element `TaskBatchResult`, the terminal `ImmediateResult` and observation, and body-completion diagnostics covering the combine. Empty input is rejected, mirroring the empty-group-with-combine rule. Resolves BACKLOG O-6.
- Nullability: the batch mapper (`Par.map` / `Par.mapAndCombine`) is now `Function<? super T, ? extends @Nullable R>` and the combine input is `List<@Nullable E>`, spelling out the long-documented "successful null element" contract for nullness-aware consumers (JSpecify/Kotlin). Annotation-only change; no bytecode or behavior difference.

- Add `Checkpoints.remaining()`: a read-only query for the current scoped task's remaining deadline budget. It returns `Optional.empty()` outside any scoped task, the resolved non-negative budget inside one (reading the running task's own token, so nested tasks see their own tighter budget), and exactly `Duration.ofNanos(Long.MAX_VALUE)` for a scope with no deadline. It never throws for a cancelled token, never consumes the interrupt flag, and neither cancels nor mutates state.

- Preserve internal execution-phase snapshots through nonblocking `ExecutionPhaseHintFuture.phase()`
  while removing general phase callbacks and their ordering monitors. Running cancellation remains
  queryable during delayed or throwing interrupt delivery; body-exit and runner safety remain intact.

- Add `ImmediateResult<T>`: terminal value-or-throwable data, successful null supported, all value reads wrap the stored cause in ExecutionException. `asFuture()` returns an already completed, non-cancellable ListenableFuture; cancellation is failure data (`isCancelled=false`). Both get overloads preserve interruption, and listeners use the consumer's executor outside business resource lifetime.

- Add `TaskGraphObservationScope.reportFuture()` and the top-level immutable `TaskGraphReport`: each observation scope publishes its close-time detection result exactly once — a report carrying the executor cycle and self-loop flags, the rendered task/executor edges of the cycle, and a `Status` of `DISABLED`, `NO_ISSUE`, or `ISSUE` — backed by an internal `SettableFuture` and exposed as a read-only view whose `cancel(...)` returns `false`. Reports are library-created only, and any normally returning `close()` publishes before it returns.

- Add frozen final observations on synchronous results, carrying identity, timings, outcomes, failures and actual successful values. Never-started tasks retain zero start/end times; missing final observations are explicit after cleanup expires.
- Retain internal per-task body-exit state and observation barriers for bounded cleanup and runtime quiescence; cancelled future completion remains distinct from actual body exit.
- Single tasks use one-member groups with Callable, declared result type, scoped deadline/TTL and terminal ImmediateResult.
- Add `TaskBatchResult.valuesOrThrow()` — the "run these, give me the results, fail if any failed" path in one call — and `TaskGroupResult.orThrow()`, so a group whose member threw can no longer be read as successful by a caller that forgets to inspect `outcome()`.
- Add `TaskGroupResult.outcomeCounts()` and `reportString()`, symmetric with the batch report.
- Add `ParRuntime.awaitQuiescence(Duration)` and `inFlight()` so application shutdown hooks can join a closing topology.
- Checkpoints now treat an expired deadline as cancelled on the wall clock: an expired token commits `TIMEOUT` at the next checkpoint even when the timer thread has not run yet, so deadline enforcement no longer depends on scheduling punctuality.
- Warn once at `ParRuntime.Builder.build()` when a registered executor is not a `ThreadPoolExecutor` the library can see through (e.g. a pre-wrapped `listeningDecorator`), since blocking-risk detection is silently disabled for it; `rejectEnqueue` javadoc now states it is honoured only by `SmartBlockingQueue`-backed pools.
- Add `Class<T>` query overloads — `GroupValues.valueOf(String, Class<T>)` and `valueAt(int, Class<T>)`, `TaskGroupResult.resultOf(String, Class<T>)` and `resultAt(int, Class<T>)` — the query-side counterparts to the `Class` overloads the declaration chain already offers. Each delegates to its `TypeToken` overload through `TypeToken.of(...)`, so the null check, the unknown-name rejection, and the exact-declared-type requirement are identical; parameterized member types still need a `TypeToken`. Source note: a literal-null call such as `valueOf(name, null)` no longer compiles, because the literal matches both the `Class` and `TypeToken` overloads — cast it (for example `(TypeToken<String>) null`) if such a call exists.
- Add the `(TaskOptions, Class<T>)` declaration overloads — `GroupStart.par`, `GroupStep.par`, and `GroupStep.combine` — completing the `Class<T>` shorthand: every `TypeToken` form of the declaration chain now has a `Class` counterpart, so a member or combine that sets its own options no longer has to fall back to `TypeToken.of(Foo.class)`. Each delegates to its `TypeToken` overload through `TypeToken.of(...)`, so validation and the runtime type check are identical. Source note: a literal `null` type argument in the options form no longer compiles, because it matches both overloads.
- `ImmediateResult.toString()` names the outcome and either the value or the failure (`ImmediateResult[outcome=USER_FAILURE, failure=java.lang.IllegalStateException: boom]`), so a logged or debugged batch or group result reads without unpacking it. The format is diagnostic, not a parsing contract; identity stays reference identity (no `equals`/`hashCode`).

### Performance

- Share one completion aggregate between `CancellationToken.bind` and batch retention instead of building two, and skip task-graph bookkeeping entirely when no observation scope is active.
- Make the task-group join test O(1) via a success counter, derive the task, executor-name, and executor-identity graphs once per recorded-edge version instead of rebuilding them per read, and replace per-unit `SecureRandom` UUID generation with process-local sequence ids.
- Hold one deadline scheduler on `ParRuntime` instead of constructing one per `CancellationToken.bind`: the wrapper is immutable over the two services it dispatches to, so a ten-member group no longer builds eleven identical instances. Precompute the task group's member-and-combine list, which the cancel cascade rebuilt once per completing task.

### Fixes

- Preserve the original task failure while freezing batch/group results on an interrupted caller,
  including terminal combines and zero cleanup grace, without consuming the interrupt flag.
- Propagate checkpoint-driven member and combine TIMEOUT to the group even when the inherited
  deadline skips a redundant member timer; keep first-wins and business failure attribution.
- Attempt ISSUE diagnostics after report publication even when a direct listener throws Error,
  and retain detection Error as primary when publication also throws.
- Reject a null `Par.map` function before admission for nonempty, empty, and null inputs.
- Correct bilingual context/cancellation/client recipes, align the body-completion test class with
  its filename, and report snapshot publication from the actual deploy outcome.
- Freeze each batch element's outcome as of the moment it settled. A `Par.map` or `mapAndCombine` element (or combine) whose body raised its own `CancellationException` or `InterruptedException` commits the batch token's `FAIL_FAST`, and the freeze read the token afterwards, so the element that caused the cascade was reattributed to it: a single such element read `USER_FAILURE` or `FAIL_FAST` at random and `valuesOrThrow()` switched between `ExecutionException` and `CancellationException`; when every element threw, all of them read `FAIL_FAST` deterministically. Each element now pins its attribution in a listener registered before the token is bound — the moment a group member is classified — so it freezes as `USER_FAILURE` carrying the body's own throwable, as `TaskCompletion.failure()` and the user guide promise. One more frozen outcome follows from the same rule: an element its executor cancels directly (a registered executor is handed the element's own future, so a `shutdownNow()` caller cancelling the returned tasks does this) now freezes as `MEMBER_CANCELLED`, like a directly cancelled group member, instead of the `FAIL_FAST` its own cancellation committed; the siblings it takes down still read `FAIL_FAST`. See `design/batch-settle-attribution.md`.
- Correct the build-time warning for a registered executor the library cannot see through. It told every caller to "register the physical `ThreadPoolExecutor`", which is wrong advice for an executor that starts a fresh thread per task, such as `Executors.newVirtualThreadPerTaskExecutor()` — that is not a decorator, and Java 21 callers following the advice have no physical pool to register. The warning now scopes the fix to a wrapper around a physical pool and states that a per-task-thread executor cannot be starved by a child queued on the same pool, so blocking-risk detection does not apply to it.

- Diagnose body/resource-close failures that arrive after cancellation settled the future, retaining original/suppressed exceptions and protecting runner cleanup from throwing log handlers.

- Make `VariableLinkedBlockingQueue.drainTo` exception-safe: a target that throws mid-drain no longer loses already-unlinked elements or drifts the element count, which previously corrupted the queue permanently (later `poll`/`take` threw `NullPointerException`).
- Wake producers parked on an over-capacity `VariableLinkedBlockingQueue` after a capacity shrink followed by `clear()`/`drainTo`: the not-full signal now fires on the `count >= capacity` crossing instead of only at exact equality.
- Fix a sliding-window race in which a batch element already handed to the executor could be reported as `SUBMISSION_FAILURE`: the index is now claimed before the executor handoff so it is never abandoned afterwards.
- Fix a permanent hang when an element runs on the submitting thread. A batch wired its deadline only after every element was handed off, but an element whose executor rejects it and runs it inline — or whose executor is a direct executor service — occupies the submitting thread, so an element body waiting on a later element of its own batch held the only thread that could submit that element, and the timer that would have broken the cycle was never installed. `Par.map` never returned, and the thread state stayed a plain `WAITING` that no deadlock detector reports. Every entry point now binds its `CancellationToken` before submitting, as task groups already did, so the deadline covers the submission window itself and its cancellation reaches a body already running inline. This affects any executor that runs a rejected task on the calling thread, such as a `ThreadPoolExecutor` configured with `CallerRunsPolicy`, and any direct executor service. See [binding](design/cancellation-propagation.md#bind-protocol).
- Stop a task body from leaving its interrupt flag on a thread the library borrowed. A body running inline runs on the caller's thread, or on the library's submitter thread during a sliding-window refill; restoring the interrupt flag the way `InterruptedException` handling requires therefore left it set on a thread that outlives the task. The consequences were a caller whose next blocking call threw instead of returning the batch verdict, and a refill loop whose blocking take failed at once and abandoned every element still unsubmitted — of 12 submitted elements, 5 ran and the rest reported `SUBMISSION_FAILURE`. A prepared task now clears the flag when it starts running and restores the entry state when it stops, as `ThreadPoolExecutor.runWorker` does for a pooled worker; a pooled worker is already immune, so nothing changes there.
- Commit `TIMEOUT` synchronously in `CancellationToken.bind` when the deadline has already expired, instead of scheduling a zero-delay timer: members of such a group are canceled before the submission loop, so they no longer enter user code and the group no longer risks reporting `SUCCESS`.
- Make a task group's outcome independent of completion order: a recorded member or terminal-combine failure now takes precedence over a still-`RUNNING`/`SUCCESS` group token, so a lone or last-completing failure reports `USER_FAILURE`/`SUBMISSION_FAILURE` instead of `MEMBER_CANCELED`.
- Report a `mapAndCombine` whose combine runs on the caller's own starvation-prone pool as the executor self-loop it is. The caller blocks until the combine finishes, but the graph recorded only the caller's wait for the batch and a batch-to-combine edge kept out of the executor projection, so this shape reported `NO_ISSUE` while the same shape built from a group combine reported the self-loop. The caller's wait for the combine is now recorded and projected; the batch's own edge to the combine stays a non-projecting `JOIN`, so a combine on the batch's own pool is still no self-loop.
- Stop reporting a false executor self-loop for a top-level batch on a pool registered as `ParId.of("NA")`. Top-level units hung under an invented `root` node whose executor label was the literal `NA`, and when no executor identity was recorded the detection fell back to label keys, so that pool formed an `NA -> NA` self-loop and the report read `ISSUE`.
- Refresh the task-graph detection snapshot whenever an edge is recorded: `TaskGraphObservationScope.hasTaskCycle()`, `hasSelfLoop()`, `hasExecutorCycle()`, and `hasExecutorSelfLoop()` used to answer from graphs memoized on the first query, so edges recorded after an earlier negative answer stayed invisible and a close-time detection event could combine flags from one version of the graph with rendered edges from another. A query now covers every edge recorded before it, and one `close()` pass reports all flags and rendered edges from a single immutable snapshot. Because the snapshot builds every derived view eagerly, a deadlock-prone edge that has no renderable executor names is now skipped when building the label-keyed executor graph instead of failing the query with `NullPointerException`; the edge stays in the task graph, exactly as it already was for the identity graph.
- Keep a task group's convergence barrier counting even when a completion callback throws. The increment that every task owes the barrier ran last, after the combine submission, the cascade cancellation, and fail-fast — all of which call back into user-visible code (the combine's executor, member-future listeners, and, through them, a nested group's own convergence). An `Error` escaping one of those steps skipped the increment, and because the barrier compares for exact equality, the completion future then never completed: no timeout, no exception, no result. The increment now runs in a `finally` block, so a task that reached a terminal state is always counted.
- Terminate a prepared task future when the handoff to the executor throws, instead of propagating the failure. A future that was never submitted has no worker to complete it, so letting the throw escape left it pending: a batch that never drained, or a task group whose combine could never be counted. The submission kernel now fails the future with `SubmissionException` for any throw from `execute()` — including an executor that violates its contract by throwing an `Error`, and an executor that fails while enqueuing (`OutOfMemoryError`) — mirroring how an ordinary rejection without the caller-thread fallback is already reported.
- Saturate the remaining deadline arithmetic everywhere it is derived. Four sites still subtracted `System.nanoTime()` without a guard: `CancellationToken.remaining()` and its `bind` deadline check, `MultiTaskContext.resolveDeadlineNanos`, `ParRuntime.awaitQuiescence`, and the close-grace derivation of `TaskGroup` and `TaskBatchResult`. On a platform whose monotonic origin sits far in the negative past — `nanoTime()` may legally be negative — a live deadline could subtract into a wrapped, negative "remaining time". The visible failures were a `close()` that skipped its body-exit wait, a wait that returned immediately, and, worst, an explicit timeout silently resolved as "no deadline". All of them now go through one saturated helper (`Deadlines`), which keeps `Long.MAX_VALUE` meaning "no deadline" and never a wrapped negative.

- Read a supplied executor's blocking risk from its structure instead of its type. `ThreadPoolExecutor` used to mean `BOUNDED_PLATFORM_POOL` unconditionally, so `newFixedThreadPool(n)` — the most common registration of all — was labelled bounded while its unbounded `LinkedBlockingQueue` absorbed work without limit and `maximumPoolSize` never took effect. The classification now reads the work queue's capacity and the thread upper bound together: a finite queue with finite threads stays `BOUNDED_PLATFORM_POOL`, an unbounded queue or an unbounded thread bound becomes `UNBOUNDED`, and an executor whose structure cannot be read stays `UNKNOWN`. `VIRTUAL_THREAD_PER_TASK` remains unproduced: the Java 8 baseline cannot name a virtual-thread executor type, and probing for one by class name would be a guess rather than a read.
- Decide `executorDeadlockProne` from where a submission goes when every worker is busy, rather than from the classification. Both facts used to come from one value, so moving fixed pools out of `BOUNDED_PLATFORM_POOL` would have silently dropped deadlock-cycle coverage for pools that can genuinely deadlock. `ThreadPoolExecutor` offers to its queue before growing past `corePoolSize`, so a buffering queue takes the child, parks it behind the blocked worker, and the pool never adds a thread — however `maximumPoolSize` is configured, which is why the thread bound alone is not the fact to read. A zero-capacity handoff queue refuses the offer and forces a new worker or an explicit rejection, so a cached pool is no longer marked deadlock-prone.
- Report an inert enqueue refusal instead of leaving it silent. Only `SmartBlockingQueue.offer` reads `rejectEnqueue` or `TaskType.CPU_BOUND`, so on any other queue, where neither option can take effect, tasks queued up while the caller believed the protection was running. The first submission through such a `Par` that requests either now logs a single `WARNING` naming the `Par`, the option, and the fix; it is emitted once per `Par` for both options together — for a `mapAndCombine` combine, by the combine's `Par`, whose executor runs it — never per task, and it does not throw or change submission behavior.
- Align the batch submission path with the handoff-failure contract. `SlidingWindowSubmitter` caught only `RuntimeException` from `execute()`, so an executor throwing an `Error` at the handoff — a contract violation, or a failure while enqueuing such as `OutOfMemoryError` — escaped `Par.map`, orphaning the in-flight window and leaving every not-yet-submitted element's future pending forever. Both the initial-window and the sliding-window catch sites now cover `Error` as well: every affected element fails as `SUBMISSION_FAILURE` with the original error as cause, the same verdict the group path already produced.
- Executor handoff failures after admission (rejection, Error or a sneaked checked throwable) return SUBMISSION_FAILURE with SubmissionException preserving the original cause across Batch and Group. Public execution entries do not rethrow based on timing; validation stays synchronous, aggregate OrThrow methods raise recorded failures. Handoff Errors retain one SEVERE diagnostic per failure.
- Reject installing a closed `ParRuntime` into the global slot. `installGlobal` used to accept a closed instance; because `close()` only uninstalls from its own first-run branch, the idempotent second `close()` then could not release the slot, and every later `installGlobal` failed with "already installed" — an unreleasable global slot that contradicts the documented "close releases the slot so a restarted container context may install again" lifecycle. Installing a closed instance now fails with `IllegalStateException` without occupying the slot, and an install that races `close()` of the same instance undoes itself, so the slot never retains a shut-down instance.

### Packaging and documentation

- Require JDK 25 as the build JDK: the `requireJavaVersion` enforcer is now `[25,)`, and the CI matrix, the CodeQL analysis, the release job, and the `java8-runtime` build step all build on JDK 25; the matrix previously included 11 and 17, and CodeQL and release built on 17, each failing the enforcer before compiling anything. The `java8-runtime` job keeps its two-JDK shape, building the artifact on JDK 25 while still running the public-API consumer on Java 8. Bytecode targets are unchanged — release 8 for the library, release 11 for tests.
- Document whether a body can be starved of a thread based on the registered executor's structure, the submission-direction rule behind `executorDeadlockProne`, and the once-per-`Par` inert-`rejectEnqueue` warning in the user guide, in both English and Chinese.
- Set the development version to `0.3.0-SNAPSHOT` and publish it to the Central snapshot repository; `0.2.0` stays the latest stable release. The root project, `demo/`, and `verification/maven-central-consumer/` now agree on that version, so a local `mvn install` no longer writes a differently-versioned artifact over the released `0.2.0` coordinates.
- Rewrite the README quick start for the `0.3.0` line: exact snapshot coordinates including the Central snapshot repository, a `ParId`-based sample that compiles against this tree, and the two contracts a first caller needs — the forced timeout choice and batch fail-fast. The duplicate English `README.en.md` is gone; `README.md` (English) and `README.zh-CN.md` (Chinese) are the entry points, and the link checker now covers the Chinese README as well.
- Point the `verification/maven-central-consumer` public-API test at the current API line, so the Java 8 runtime job exercises the artifact this tree builds; use `scripts/verify-maven-central.sh` to resolve a published version from Central instead.
- Remove in-repository analysis and scratch material: `reports/`, `wiki/`, `blogs/`, `guava-monitor-code-reading-report.html`, the stale duplicate article set under `demo/articles/`, and `verification/defect-repro/` together with the report it reproduced. The material remains available on the `backup/scratch-materials` branch.
- Isolate `scripts/verify-maven-central.sh` from the shared local Maven repository and validate its version argument. The script now resolves the published artifact into a fresh `mktemp` repository it deletes on exit, and rejects any version that is not a plain Maven version, so a path-shaped argument can no longer steer its `rm -rf` cleanup outside the artifact directory — previously `../foo` or `1.0/../../x` escaped the version directory. Cleanup covers catchable termination too: explicit SIGINT/SIGTERM traps exit with the conventional 128+signal code, which still runs the EXIT cleanup. `scripts/test-verify-maven-central.sh` locks both guards in with offline fake-mvn runs.
- Publish the `0.3.0-SNAPSHOT` from a push to the development branch instead of by hand: `snapshot.yml` compares Central's snapshot against the branch tip in UTC days, and when the branch has moved past it, verifies the library and the demo before deploying with the release profile. Snapshot publishing used to happen only when someone pushed the `v0.3.0-SNAPSHOT` tag, which let the published artifact fall weeks behind the tree — long enough that the README quick start no longer compiled against the snapshot coordinates it recommends. The trigger is a push rather than a schedule because GitHub registers a workflow only from the default branch, so a `schedule` in a file that exists only on `dev/v0.3.0` never fires and `workflow_dispatch` is not offered for it either. The UTC-day comparison is the rate limit, holding automatic publishes to one per day; both timestamps are UTC `yyyyMMddHHmmss`, so they compare as integers and no date arithmetic is needed. Pushing the `v0.3.0-SNAPSHOT` tag by hand still works, and is now the way to publish on a day the branch does not move.
- Make public API breaks visible on pull requests. The CI `build` job compiles the merge base and runs `scripts/check-api-surface.py`, which compares the public and protected members of public types between the merge base and the head through `javap`. A removed member or a changed signature fails the job unless the pull request also changes both migration guides of the `pom.xml` release line (`docs/en/migration-v<major>.<minor>.md` and its `docs/zh` counterpart); additions never fail and are listed in the job summary. Before this, reviews and release notes depended on the author noticing a removal or a signature change.

## [0.2.0] - 2026-09-10

### Breaking changes

- Replace `ParConfig`, `ParOptions`, `ExecutorResolver`, and legacy `Par` entry points with immutable `GlobalPar`, executor-bound `Par`, and per-batch options. The per-batch type is finally named `BatchOptions`; the intermediate `ExecutionOptions` and `BatchExecutionOptions` names from earlier `0.2.0-SNAPSHOT` builds do not survive.
- Make `BatchExecutionContext` the source of task scope state, including cancellation, deadlines, nested batches, and executor identity.
- Consolidate the public API and callback types into the root `io.github.monadrome.parallelinscope`
  package. Cancellation, context, graph, scheduling, and maintenance implementation types now share
  that package as package-private kernel code; only the independent `DrainingBlockingQueue` and
  `VariableLinkedBlockingQueue` remain in `.queue`. `SmartBlockingQueue` moves to the root package.
  The former `.scope`, `.cancel`, `.context`, `.internal`, `.spi`, and `.control` packages are
  removed without compatibility shims.
- Hide implementation-only API that was public solely for cross-package access, including runtime
  contexts, task graph data, execution-phase futures, submission helpers, purge machinery, and
  internal `CancellationToken` transitions.
- Rename `TaskGroupSpec` to `TaskGroupDefinition`, its nested `MemberSpec` to `TaskDefinition`, and `members()` to `tasks()`. These objects record reusable task definitions rather than specifications for execution.
- Move the Maven coordinates and the root Java package from the account's former name to its current one after the GitHub account rename `huatalk` → `monadrome`: `io.github.huatalk:parallel-in-scope` → `io.github.monadrome:parallel-in-scope`, and `io.github.huatalk.parallelinscope` → `io.github.monadrome.parallelinscope` for imports, `package` declarations, and service loading. `0.1.0` remains published under the old coordinates on Maven Central; the `0.1.0` section below keeps the historical coordinate.
- Rename `GlobalParLivelockPolicy` to `GlobalParDeadlockPolicy` and `LivelockListener` to `DeadlockDetectionListener`; the graph reports potential deadlock structures, not runtime livelock.
- Replace the abrupt-close `ClosableBlockingQueue` (recovery lists, `remainingList()`) with `DrainingBlockingQueue`: `close()` rejects producers while consumers keep draining queued elements until the `DRAINED` terminal state. No custom shutdown exception types are introduced: write rejections throw `IllegalStateException`, drained reads throw `NoSuchElementException`.
- Merge `TaskGraph` into `TaskGraphObservationScope`: the observation scope is now a request-level `TransmittableThreadLocal` global (identity-propagated to worker threads), owns the graph lifecycle (`install`/`restore`/`data`/`logTaskPair`/`hasXxx` statics), and runs deadlock detection in `close()`. The former `TaskGraph.Data` is now the top-level `TaskGraphData`; `previousData()` and `complete()` are removed.
- Make the typed key an abstract class whose anonymous subclass captures the member result type at runtime (Guava `TypeToken` style: `new TaskKey<List<Order>>("orders") {}`). The type is named `TaskKey` rather than `TaskRef`: a key identifies a definition slot and compares equal by its name alone, so a key claiming a supertype of the registered type is equal to the registered key. The key names a slot that may be a member or the terminal combine, so `TaskKey.memberName()`, `TaskDefinition.memberName()` and `CombineDefinition.memberName()` become `name()`. `TaskGroupDefinition.Builder.task` takes the key as its first argument and no longer takes `memberName`; `TaskDefinition.ref()` and `CombineDefinition.ref()` are renamed to `key()`; `TaskGroup.future(key)` rejects a key whose raw result type does not cover the type the member was registered with.
- Remove `TaskGroupCompletionReason`; `TaskGroupResult.completionReason()` becomes `outcome()` returning `TaskOutcome`. A fail-fast group now reports the failed member's own outcome (`USER_FAILURE`/`SUBMISSION_FAILURE`) instead of `FAILED`, and group-wide cancellation reports `GROUP_CANCELED`.
- Rename `CancellationToken.State` values onto the `TaskOutcome` vocabulary: `FAIL_FAST_CANCELED` → `FAIL_FAST`, `TIMEOUT_CANCELED` → `TIMEOUT`, `MUTUAL_CANCELED` → `CANCELED`, `PROPAGATING_CANCELED` → `PROPAGATED_CANCELED`. `code()` values and `shouldInterruptCurrentThread()` semantics are unchanged.
- Fix the `ExecutionPhase.CANCELLED_BEFORE_RUN` spelling to `CANCELED_BEFORE_RUN`.
- Remove `GlobalExecutionPolicy` (it only carried the task-listener list): register listeners directly on `GlobalPar.Builder` via `taskListener(...)` and per-Par `parTaskListener(name, ...)` (repeated calls append; the override still replaces the default list for that Par), and read them via `GlobalPar.taskListeners()` / `taskListenersFor(name)`.
- Rename `AsyncBatchResult` to `TaskBatchResult` (the nested `BatchReport` keeps its name).
- Rename the internal `ConcurrentLimitExecutor` to `SlidingWindowSubmitter`.
- Rename `TaskGraphObservationContext` to `TaskGraphObservationScope`: it is a closeable observation scope, and the naming rule is now that `Scope` marks lifecycle scopes (`SubmissionScope`, `TaskGraphObservationScope`) while `Context` marks data carriers. `MultiTaskContext.taskGraphObservationContext()` is renamed to `taskGraphObservationScope()` accordingly; `GlobalPar.openTaskGraphObservation()` keeps its name.
- Neutralize the batch-biased `MultiTaskContext` vocabulary, since one context backs both `Par.map` batches and task-group members: `batchId()` → `unitId()`, `taskName()` → `name()`, `parLabel()` → `executorLabel()`, `parent()` → `structuralParent()` (a member's cancellation parent is the group token inside `cancellationToken()`, not this field). `TaskContext.batchContext()` becomes `multiTaskContext()` and `SubmissionScope.currentBatch()` becomes `current()`. Deadline resolution for batches, group members, and groups now shares a single `MultiTaskContext.resolveDeadlineNanos` path.
- Make `TaskKey.name()` the single name of a task-group member or terminal combine. Its checkpoint name, task-listener `taskName()`, and nested task-graph label now use the key name; batch and group names are unchanged. Rename `TaskGroupResult.failedMemberName()` to `failedTaskName()` because the first failed task may be the terminal combine.
- Split the shared `MultiTaskOptions` superset into one option type per scope: `BatchOptions` for `Par.map` (name, parallelism, timeout, task type, enqueue policy), `TaskGroupOptions` for `TaskGroupDefinition.builder` (name, timeout, listeners), and `TaskOptions` for `TaskGroupDefinition.Builder.task` and `buildWithCombiner` (timeout, task type, enqueue policy). A member or combine is a single task, so its options no longer declare a name, a parallelism, or listeners: a field its only consumer never reads is now unrepresentable instead of silently ignored. The three types share no supertype, so the role is chosen statically by the parameter position and passing a group option to a member no longer compiles.
- Replace `TaskGroupDefinition.Builder.combine(key, parName, function, options)` with the terminal `buildWithCombiner(key, parName, function[, options])`, which registers the combine and returns the finished definition in one call. A combine depends on every member, so declaring it is now the last step of a definition rather than a separate registration followed by `build()`; the registration validation (null arguments, name collision, at most one combine) is unchanged.
- Make the timeout a type-level invariant instead of a `build()`-time check: `timeout(name, Duration)` and `inheritTimeout(name)` are the only factories (`TaskOptions` factories take no name), so a missing or doubled declaration cannot be constructed at all. Options are now built with static factories and immutable withers rather than a builder, and `MultiTaskContext.resolve` takes the package-private `UnitSpec` carrier instead of a public option type, so the kernel no longer depends on public options and a member no longer resolves an unused parallelism.
- Narrow every task execution future to `TaskFuture`: `TaskBatchResult.results()` elements, `TaskGroup.members()`, `TaskGroup.findMember(String)`, `TaskGroup.future(TaskKey)` (including the terminal combine), and `TaskGroup.completionFuture()` now declare `TaskFuture` instead of `ListenableFuture`. Source compatible (the interface extends `ListenableFuture`), binary incompatible: recompile against this version. `TaskBatchResult.submitCanceller()` deliberately stays a plain `ListenableFuture` — it is a control handle, not a task execution.
- Wrap an abandoned batch element's cause in `SubmissionException`. A batch rejected at initial submission, or one whose remaining elements are abandoned by an interrupted submitter, now fails those elements with a `SubmissionException` carrying the original cause, so they report `SUBMISSION_FAILURE` instead of `USER_FAILURE`. Read the original rejection or interruption through `getCause()`.

### Features

- Add `TaskGroupDefinition.Builder.task(key, parName, callable)` for members that run under the group deadline: it is exactly the four-argument form with `TaskOptions.inheritTimeout()`, so a member that needs no tighter budget, different task type, or different enqueue policy declares no options. The forced deadline choice remains at the group level, and a member that inherits the group deadline still cannot outlive it. The terminal combine gets the same treatment through `buildWithCombiner(key, parName, function)`.
- Add the public `TaskFuture<T>` contract and its package-private-constructed `Task<T>` implementation: every delivered task execution future reports its `taskName()`, `outcome()`, `deadlineNanos()`, `remaining()`, and `failure()`. The view is additive over `ListenableFuture`, so Guava combinators and code that never checks the interface are unaffected; `FluentFuture.from(task)` remains the route to fluent chaining.
- Bind existing futures into a task scope with cancellation, timeout, and fail-fast behavior.
- Support custom schedulers and isolate timer callback dispatch from timer threads.
- Add immutable multi-`Par` `GlobalPar` topology, deadlock and purge policies, and explicit observation scopes.

### Fixes

- Make completion-service cancellation visible to `ThreadPoolExecutor.purge()` by queuing and returning the same Future task.
- Add opt-in `SmartBlockingQueue` purge maintenance gated by queue pressure and estimated cancelled-task ratio.
- Coalesce concurrent cancellation signals without sliding-delay starvation or lost follow-up purge demand.

### Build policy

- Maven compiler `failOnWarnings` is currently `false`; revisit this before publishing a stable release.

### Documentation and tests

- Record task/Future lifecycle and event-coalesced purge decisions as architecture decision records.
- Add layered Cartesian and latch-controlled concurrency coverage for cancellation, queue mutation, and purge races.

Artifacts:

- Maven Central: `io.github.monadrome:parallel-in-scope:0.2.0`
- GitHub release: [v0.2.0](https://github.com/monadrome/parallel-in-scope/releases/tag/v0.2.0)

## [0.1.0] - 2026-07-18

Initial public release.

- Structured-concurrency toolkit for Java 8+.
- Cooperative cancellation, fail-fast execution, timeout handling, and parent-to-child cancellation propagation.
- Bounded sliding-window scheduling for batch work.
- Cross-thread `ThreadLocal` context propagation.
- CPU/IO-aware scheduling and task/executor graph cycle detection.
- Monitoring SPI for task execution, queueing, and failures.
- Runnable Java 8 demo project and bilingual documentation site.

Artifacts:

- Maven Central: `io.github.huatalk:parallel-in-scope:0.1.0` (published under the account's former name; the coordinate and package move to `io.github.monadrome` in 0.2.0)
- GitHub release: [v0.1.0](https://github.com/monadrome/parallel-in-scope/releases/tag/v0.1.0)
