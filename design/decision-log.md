# Decision log

This log keeps what remains valuable after a proposal or analysis is rejected, superseded, or
harvested: the conclusion, each rejected direction with at least one reason, and where the current
rule lives. Read it before reopening an old direction. It prevents re-proposals; it does not define
current behavior, which belongs to the live contracts routed in [AGENTS.md](AGENTS.md).

Rules for entries:

- Every rejected or superseded direction carries at least one reason, so a later maintainer who
  wants to revoke the rejection knows which argument to overturn. "Superseded" alone is not a reason.
- Entries are self-contained. Keep prior choices, constraints and evidence limits here.
  Preserve required test evidence under the verification policies.
- A conclusion that must stay closed against re-proposal in reviews or triage belongs in an ADR;
  the entry then keeps one sentence and the ADR link.
- `proposal:P<NNNN>` is a plain-text marker for a retired proposal number. Numbers only grow; see
  [proposal-lifecycle.md](proposal-lifecycle.md) for allocation.

## Landed proposals whose rejected alternatives live in contracts

These proposals landed; their rejected directions and reasons were harvested into the contract or
ADR named here, so this log does not repeat them.

| Proposal | Current home of the rationale |
|---|---|
| `proposal:P0001` request cancellation input (`cancelOn`) | [cancellation-propagation.md](cancellation-propagation.md#explicit-request-cancellation-inputs) |
| `proposal:P0025` internal cancellation token | [cancellation-propagation.md](cancellation-propagation.md#token-kernel-type) |
| `proposal:P0025` `TaskType` as a workload-fit diagnostic | [Screening history](#workload-screening) and [removal](../adr/0016-remove-tasktype-and-workload-fit-screening.md) |
| `proposal:P0026` runtime executor wait graph | [task-graph.md](task-graph.md) (rejected: request scope, static queries and policy switch, enumerating all cycles, aging by time, refusing on a cycle) |
| `proposal:P0039` TaskId closed hierarchy | [task-identity.md](task-identity.md) (rejected: phantom tags + Kind enum, value-only single class, two independent top-level classes) |
| `proposal:P0033` adopted future members | [task-group-adopted-futures.md](task-group-adopted-futures.md) |
| `proposal:P0034` checkpoint cancellation acknowledgement | [interruption-contract.md](interruption-contract.md#per-role-rules), [synchronous-scope-exit.md](synchronous-scope-exit.md#interruption-and-bounded-cleanup) |
| `proposal:P0024`, `proposal:P0028` comment and Javadoc layers | [ADR 0012](../adr/0012-contract-and-implementation-comment-layers.md); remaining work in [test and static analysis follow-ups](../contributing/conventions.md#test-and-static-analysis-follow-ups) (from `P0029` and `P0030`) |

`proposal:P0035` (execution / execution exit naming) landed in
[interruption-contract.md](interruption-contract.md#three-owners). Its rejected names are kept here because
the contract records only the chosen terms:

- `task exit`: shorter, but supplies no noun for one run of task code.
- `completion` / `finish`: readers confuse them with future completion, the very boundary the
  rename protects.
- `termination`: suggests abnormal termination or resource destruction.
- `return`: does not cover exceptions or cancellation.
- `not running`: describes a momentary scheduling state, not an irreversible exit confirmation.
- Keeping `body` as kernel-only vocabulary: keeps two live terms for one concept.

## Execution, cancellation, and deadlines

### No unbounded timeout factory (2026-10-27, maintainer decision)

There is no `BatchOptions.unbounded`, `TaskOptions.unbounded`, or group entry without a budget.

- The deadline is the only liveness source of synchronous `map` / `runAll`: they wait
  uninterruptibly, caller interruption does not cancel them, and the public surface has no running
  handle. In a top-level scope without a deadline, one execution that ignores interruption hangs the
  calling thread forever.
- It breaks the stated "timeout or inherit, no third state" invariant and removes no omission
  (question 1 of [first-principles.md](first-principles.md) fails).
- `timeout(Duration)` already expresses a loose operational bound, which doubles as a production
  guard; the cost is one timer per scope, removed on settlement (question 2 fails).
- The existing no-timer path for the sentinel is not an argument for adoption.

Reopen only with a concrete case where every finite bound is harmful rather than inconvenient,
together with a liveness design for a scope without a deadline. The orthogonal saturation defect
(an astronomically large timeout reaching the sentinel) was fixed separately: explicit timeouts
clamp below the sentinel, see [synchronous-scope-exit.md](synchronous-scope-exit.md#interruption-and-bounded-cleanup). The
supporting analysis was temporary input and its conclusion is recorded here; the draft is not
retained in the release tree.

### No public time-source SPI (2026-10-27)

`ParRuntime.Builder`'s `ticker` and `timeoutScheduler` stay package-private test seams.

- Only half of time can be virtualized. Deadline decisions, `remaining()`, and the timeout timer
  follow a virtual clock, while bounded cleanup waits, observation timestamps, and
  `awaitQuiescence` stay on real time by contract, and sleeps, IO, and timed parks inside executions
  are outside the library's control. Tests would be deterministic in a world that differs from
  production.
- A misconfigured clock removes liveness: a frozen clock or a scheduler that never fires makes
  synchronous `map` / `runAll` hang uninterruptibly, and the hang spreads through nesting.
- The cost is the promise, not the code: a public seam needs a contract for paired replacement
  (`build()` does not check it today), a list of controlled and uncontrolled waits, and a lasting
  constraint on the deadline mechanism.
- A separate test artifact exposing the seams: it can reach package-private seams only through a
  new public bridge type in the main artifact (a public SPI under another name) or a split package,
  which does not work on the module path.
- Not used as a reason: "users can instrument `System.nanoTime()`". It is a JIT intrinsic, JDK
  timers and `parkNanos` bypass it, and the trick breaks across versions.

Users inject a timeout plus an interrupt-responsive latch stub and wrap `remaining()` and `Par` in
their own interface; see the [testing guide](../docs/en/testing/testing-your-code.md). Reopen with a
concrete case that injected timeouts cannot cover, plus a design that answers pairing, contagion
across runtimes, fallback, and the firing thread.

### `Par.map` keeps the standard `Function` (2026-09-25, user decision)

`Par.map` takes `java.util.function.Function`; wrapping checked exceptions is caller policy. Group
members and combines keep `Callable` / `CombineBody`, which declare `throws Exception`; the
difference between entries is intentional.

- A `map(Collection, ThrowingFunction, BatchOptions)` overload: rejected because an untyped lambda
  is ambiguous between two functional interfaces, so every lambda call site stops compiling.
- Changing the parameter to a library `ThrowingFunction`: rejected because it adds a public
  functional interface and a binary-incompatible signature change while the kernel already runs
  every element as a `Callable` with the same `USER_FAILURE` attribution, so structured concurrency
  gains no guarantee.
- Accepting `Function<T, Callable<R>>`: rejected because callers still write an extra
  `x -> () -> io(x)` layer, moving the ceremony instead of removing it.
- A throwing-callback family across nested reads to unify the batch checked and group unchecked
  exception surfaces: rejected because the difference is explained in the contracts with concrete
  consuming code, and a uniform throwing surface adds public API without removing a failure mode
  (harvested from `P0022`).

Reopen only if the user explicitly restarts the decision. The user-facing summary is in the
[idea graveyard](../docs/en/design/idea-graveyard.md).

### Executor rejection belongs to the executor (v0.3)

A rejected task fails with `SUBMISSION_FAILURE` and its code never runs; running rejected work on the
submitting thread is the executor's own contract (`CallerRunsPolicy`, a direct executor service).
The current rules are in [ADR 0007](../adr/0007-bind-before-submit-and-borrowed-thread-isolation.md)
and [interruption-contract.md](interruption-contract.md).

- Encoding inline fallback in `TaskType` (`CPU_BOUND` and `IO_BOUND` inline, `MIXED` never):
  rejected because "what kind of work" and "what to do when the executor is full" are orthogonal; a
  caller would need an inaccurate type to get inline execution, and the default type silently
  enabled a path that pulls user code onto the submitting thread.
- A per-task `runOnCallerThread` option: removed before 0.3.0. Double execution was never the
  problem (`ThreadPoolExecutor` does not both enqueue and reject, and the phase CAS runs a task at
  most once). The inline path had three other defects on a borrowed thread: the task's restored interrupt flag leaked onto the caller or submitter thread; that
  dirty flag made the submit loop abandon the rest of the batch (12 elements ran 3 and reported 9
  `SUBMISSION_FAILURE`); and synchronous occupation of the submitting thread deadlocked in a way no
  deadline could rescue, because bind came after submission. The executor's own handler expresses
  the same choice once, where the pool is built.
- A rejected terminal combine is recorded as `SUBMISSION_FAILURE` and never runs inline: its
  submission happens on a convergence callback thread that the scope does not own.
- Refilling the sliding window directly from a completion listener: first rejected because, under
  saturation, `CallerRunsPolicy` makes the completing worker run the next element inline, so call
  depth grows with each consecutive rejection, and user code enters the framework completion path
  that way. It was later adopted with a non-reentrant claim gate that turns the recursion into a
  loop; see [sliding-window-refill.md](sliding-window-refill.md).
- One shared relay thread for all batches: rejected in review because `runOnCallerThread` inline
  fallback would serialize user code from unrelated batches onto one thread. The reason weakened when
  the option was removed, but `CallerRunsPolicy` causes the same serialization.
- `CallerRunsPolicy` is allowed but not recommended: it is less direct than an executor that throws,
  and while its pool is shut down it neither runs nor rejects the task, so the task is silently
  dropped.
- Benchmark probes for this decision are not kept or maintained: their numbers were measured on
  code that no longer exists, and any performance claim requires
  current measurements (see [measurement questions](../verification/benchmarks/README.md#measurement-questions)).

### Submission failures end the affected futures (v0.3)

A handoff failure after admission ends the affected futures with `SubmissionException` /
`SUBMISSION_FAILURE` instead of throwing synchronously; `valuesOrThrow()` is the batch-wide
escalation path. Rejected: throwing an `Error` from the initial synchronous handoff while the same
failure in a later sliding-window refill could only be recorded, because the result depended on
timing and callers needed two error-handling paths.

### Close and quiescence (v0.3 drafts)

The asynchronous scope and its `close()` were later removed by the synchronous exit; the rejections
that still constrain bounded waiting are:

- `close()` cancelling and then joining by default: try-with-resources has no timeout slot, so one
  execution that ignores interruption would hang `close()` forever.
- A `close(Duration)` overload: the presence of an argument would silently switch semantics.
- An unbounded `awaitQuiescence()`: a high-risk wait gets no unbounded entry.
- Forcibly stopping threads: `Thread.stop` is gone since Java 20 and the library does not own user
  threads.
- `Phaser` or `CountDownLatch` for "nobody is running": they model arrival at a barrier, not an
  occupancy count reaching zero.
- Keeping the occupancy count in `MultiTaskContext`: it would pollute the cancellation attribution
  carrier.
- Polling instead of signalling: needless wake-ups and latency when both signals already exist.
- Renaming the drain wait to `awaitTermination` and adding a new execution-exit `awaitQuiescence`:
  proposed because the old wait returned once futures drained while user code could still run, so
  "quiescence" named the wrong thing. Not done; instead `ParRuntime.awaitQuiescence` itself was
  changed in 0.3.0 to also wait for execution exit, which removed the mismatch without a second
  method. A group-level `awaitTermination` was not added because one capability would have had two
  entries.

### Executor transparency (2026-09-25)

`starvationProne()` is decided by where work is submitted, and registration warns about executors
the library cannot see through. The `BlockingRisk` classification was later deleted because nothing
read it.

- Keeping warn-only as the final state: rejected because the default safety option does nothing for
  the common plain-`LinkedBlockingQueue` pool, so users believe a protection is active when it is not.
- Making `build()` reject executors it cannot see through: rejected because it would also refuse
  `ForkJoinPool`, virtual-thread executors, and framework-managed pools, and the library has no right
  to assume a user pool's shape on Java 8.
- Classifying virtual-thread executors by probing class names: rejected because it is a heuristic
  guess, a wrong classification is worse than `UNKNOWN`, and observation must not invent facts; on
  the Java 8 baseline there is no type to test with `instanceof`.
- Installing a `SmartBlockingQueue` for the user at registration: rejected because a
  `ThreadPoolExecutor`'s work queue is fixed at construction and the user owns the pool.

## Group and batch API

### v0.3 group redesign: structure separated from execution binding

The v0.3 redesign introduced `ParId` and renamed `GlobalPar` to `ParRuntime`; its reusable
definition object was later replaced by the one-shot chain in
[group-one-shot-api-refactor-codex.md](group-one-shot-api-refactor-codex.md). Its rejected designs
still apply to any reusable-declaration proposal:

- Declaration-time futures (`TaskGroup.Declaration`): they expose a running future before the
  token, deadline, and context exist, and need placeholder, handoff, abandon, and not-submitted
  states, turning configuration errors into pending futures.
- A definition that stores `Callable`s: an immutable definition still captures short-lived and
  mutable objects through closures.
- A definition that stores a `Supplier<Callable<?>>` factory: it only moves the capture into
  another layer.
- A runtime check of whether a lambda captures anything: unreliable, because capture depends on
  compiler and JVM implementation and can be bypassed.
- A generic input or dependency bag: a function stored in the definition can still capture other
  objects, so the bag only moves the object graph by hand.
- A single-use definition: it would lose concurrent reuse of a stable structure and bring back a
  submitted-or-closed state machine.
- A definition holding only executor names, submittable on any runtime: cross-topology reuse is not a
  goal, and late resolution moves configuration errors to request time.
- Weak references, automatically closing captured objects, or killing threads: weak references can
  drop a dependency before the task runs, the framework does not know which captured objects it
  owns, and Java has no safe forced thread termination.
- Deleting `ParName` for plain `String` endpoints: reverted in review; see
  [task-group-submission.md](task-group-submission.md) for why the value type `ParId` stays.

### Curried and tuple-index group drafts (never committed)

Both drafts were superseded by the one-shot chain. The record does not state why the maintainer
preferred the chain; on the drafts' own terms, the curried form needed an arity-capped
`Assembler2..8` family (seven public types and a cliff at nine members), which the chain avoided
with a single stage type and key-based `GroupValues` access. Their individual rejections still hold;
the former tuple representation was later removed because it made the public type depend on arity:

- Accumulating task code on a reusable chain prefix: saving a prefix for reuse would freeze request
  captures into a long-lived object.
- A per-arity chain type family (`Group0..Group8`): nine public types, arity names leaking into user
  code, and no way to declare members in a loop, in exchange for an arity check that already fails
  locally and before admission.
- Untyped index keys (`future(int)`, `task(int, ...)`): binding the wrong task code to an index
  compiles, and the error surfaces as a distant `ClassCastException`.
- A per-arity typed tuple family for index access: K-1 new generic types and overloads on every
  stage for less handle boilerplate; reopen only with repeated real callers and a decided arity cap.

### Group declaration internals (recorded 2026-11-17)

Rationale recovered from source comments removed by the comment-cleanup exercise under
[ADR 0009](../adr/0009-comment-minimization-and-placement.md); the mechanisms stay in code, this
records the rejected alternatives they encoded.

- `GroupDraft` enforces one-shot linearity with a runtime stage counter that every mutating call
  verifies and then advances, so a saved earlier-stage reference, a second submission, or a fork
  off an old stage fails with `IllegalStateException`. Rejected: relying on the compile-time stage
  separation alone — the interfaces partition operations but cannot express that a view has been
  consumed, because the same draft is reachable from every stage object.
- `TaskGroupDefinition` carries members and the combine as two separate parameters, so "at most one
  combine" is structural. Rejected: one list of slots tagged by kind — the declaration layer holds
  them separately already, nothing reads them as a single sequence, and the tag would only be
  flattened on the way in and split apart again on arrival.
- `TaskGroupDefinition` does not store the owning runtime. Rejected as duplicate state:
  `checkPar` binds every `Par` to the draft's runtime at declaration and submission passes the
  runtime explicitly, so a stored copy could only ever agree with the argument.

### Batch and group aggregate reads (2026-10-27, maintainer decision)

Aggregate reads use the group's unchecked convention: `orThrow()` is the single failure gate of
`TaskBatchResult`, `BatchCombinedResult`, and `TaskGroupResult`; see
[synchronous-scope-exit.md](synchronous-scope-exit.md#public-results). The batch side's `ExecutionException` was
a leftover of `Futures.allAsList(results).get()`, and `mapAndCombine` reported a combine `FAIL_FAST`
instead of the element's failure.

- All reads checked: breaks the already compiling nested `runAll().valuesOrThrow()`, removes direct
  catching of business exception types, does nothing for the silent `outcome()` path, and runs
  against JDK 25 `StructuredTaskScope.join()` turning unchecked.
- Keeping the split and fixing only the masking: freezes an unreasoned leftover into the contract,
  with two checkedness rules for one method name.
- `ImmediateResult.valueOrThrow()` unchecked too: a single-task Either corresponds to
  `Future.get()`; only scope joins are unchecked.
- Renaming for a one-word difference; keeping `BatchReport` under a new name (it held two derivable
  fields); wrapping every failure in a new unchecked exception (overturns the group's rethrow as-is);
  a batch `failedTaskName()` (elements share the batch name, so it locates nothing);
  `BatchCombinedResult.terminationKindCounts()` (a third counting scheme).
- Converging the read surface further: positional and named lookups, `GroupValues.valueOf` versus
  `TaskGroupResult.resultOf`, and `results()` versus `members()` each carry a different failure
  meaning or type source, so removing any one removes a legitimate use. The former `typedValues`
  projection was removed later with the tuple representation because it duplicated the keyed view.

### Exhaustive result matching (2026-10-27)

Narrowly adopted as `ImmediateResult.successful()` and three-way `fold` (`proposal:P0019`); see
[synchronous-scope-exit.md](synchronous-scope-exit.md#public-results).

- A parallel `TaskResult` snapshot type: `ImmediateResult` already is the immutable terminal snapshot.
- `now` / `poll` / `await` factories over any `Future`: the public surface has no library-produced
  live future, and deriving an outcome from a user future's `isCancelled()` guesses attribution after
  the fact instead of reading the token at convergence.
- A two-step typestate chain: forgetting the last step in statement position compiles and runs no
  handler, a bigger hole than `fold`, and adds two public types.
- `onTimeout` / `onFailFast` refinements: the outcome argument of `onCancelled` expresses them, and
  a new outcome falls into one of the three shapes without changing call sites.
- `fold` on `TaskCompletion`: an observation record is not a second consumption entry.
- A single-task synchronous fetch entry: a one-element `map` and a one-member group already express
  it, and no downstream need was shown.
- Keeping the status quo and documenting a full switch: leaves "forgetting a case" to the user.
- A step builder with every outcome branch required: the simplest call site needs one lambda per
  outcome, and every new `TaskTermination` value breaks every call site.
- A visitor interface: Java 8 has no exhaustiveness check, so it breaks call sites like the step
  builder and adds anonymous-class boilerplate.
- A match chain directly on the live future without a snapshot: each handler reads the token at its
  own time, keeping the read skew the change removes.

Reopen with real consuming code that `fold` cannot express and existing entries cannot serve.

The four-way `ImmediateResult.fold` refinement (2026-11-06) keeps the one-shot result consumer but
separates `USER_FAILURE` from `SUBMISSION_FAILURE` so callers can apply different business and
infrastructure policies without rereading `outcome()`. It does not reopen the rejected FuturePath,
visitor, or typestate directions; ordinary `ListenableFuture` values still lack the frozen attribution
needed for this classification. The current contract is in `synchronous-scope-exit.md`.
The alternative returning a new `ImmediateResult<R>` was rejected because it changes `fold`'s
existing `R`-return semantics and introduces a second result to process.

### Removed `TaskCompletion` and `SmartBlockingQueue` factories (2026-10-27, maintainer decision)

`TaskCompletion.succeeded/failed` were removed: no public method accepts a `TaskCompletion`, and
seven or eight positional arguments with three adjacent raw nanosecond values froze an internal
time-reading convention into the contract. `ImmediateResult.succeeded/failed` stay because they carry
values, not observations. Rejected: declaring them supported, a builder or `Duration` factory (a new
public mechanism for test doubles), waiting for a public time source (rejected above), or Javadoc only.

`SmartBlockingQueue.create(int)` was removed: the same integer switched queue type in the factory and
was a caller error in the constructor, and the static type `BlockingQueue` forced a cast. Rejected:
aligning factory and constructor (a constructor with a weaker return type), renaming and keeping
the branch, or Javadoc only (it was already documented; the problem is one argument with two
contracts).

### Async group member `parAsync` superseded by `adopt` (2026-11-02, maintainer decision)

`proposal:P0032`'s `parAsync(key, par, AsyncCallable)` was superseded by declaring an in-flight
`ListenableFuture` with `adopt`; see [task-group-adopted-futures.md](task-group-adopted-futures.md).
P0032 had rejected accepting an already created future; that was reversed because work starting
before admission is the requirement itself (clients, caches, and `ListeningExecutorService` hand out
only futures), `runAll()` cancels unconnected sources when it throws before admission,
and callers isolate a shared future with `Futures.nonCancellationPropagating`. Not kept: the
supplier shape, which only deferred creation past bind at the price of a second member declaration
with its own TTL and executor semantics. Not started: a batch variant that limits in-flight async
calls by the parallelism window; it first needs a thread policy for refilling on third-party
completion threads.

### Resource closers removed from `adopt`; P0031 withdrawn (2026-11-06, maintainer decision)

Earlier 0.4 snapshots let `adopt` attach a `ResourceCloser` to an arbitrary future value. That API and its
closing protocol are removed: `adopt` still owns cancellation and convergence of the source, but never owns or closes
its value. `proposal:P0031`, which would have extended the same protocol to `par` and batch results, is withdrawn with it.

The removal avoids a second resource-ownership protocol beside `ClosingFuture`, including competing ownership and
possible double close of the same value. Intermediate resources belong in a `ClosingFuture` pipeline registered through
its `DeferredCloser`, or with the recipient that reads the value. This is a scope boundary, not a claim of equivalence:
`ClosingFuture.from` does not close an ordinary future's unregistered value, and `finishToFuture()` settlement does not
wait for asynchronous close. Reopen only with a concrete use case that cannot be expressed under that boundary.

## Public API surface

### API surface reduction: retained after evaluation (2026-10, from `proposal:P0002`)

The 2026-10 refresh of the public-surface inventory evaluated each item below for removal and
kept it. Do not re-propose a removal without overturning the stated reason. Open reduction
candidates that remain undecided live in in-flight proposals, not here.

- `Tuple2.of`: users writing unit tests for the public `Combiner` SPI must be able to construct
  `Tuple2` inputs; the factory is half of the SPI's testability.
- `ImmediateResult.succeeded`/`failed`: semantics documented in the user guide and used by the
  kernel's group implementation.
- `ImmediateResult.asFuture()`: the demo's highest-frequency reference form and the escape hatch
  for Guava composition.
- `Checkpoints` blocking adapters and `rawCheckpoint`: they remove the "forgot to restore the
  interrupt flag / misread `InterruptedException`" failure modes and are part of the attribution
  contract.
- The remaining `TaskGroupResult` accessors (metadata, the `resultAt`/`resultOf` family,
  `members()`, `terminal()`, `orThrow()`, `terminationKindCounts()`, `reportString()`,
  `executionExitConfirmed()`/`unexitedExecutions()`): a consistent frozen-snapshot record mirroring
  the package-private group report; cherry-picking accessors buys less than the asymmetry costs.
- `GroupValues` full family (including `typeAt`/`typeOf`): positional and named dual access plus
  type introspection is the complete read surface of group results.
- `ParRuntime` purge runtime knobs and `find`/`pars`/`inFlight`/`awaitQuiescence`/`purgePolicy()`:
  deliberately exposed mutable runtime state and dual-channel queries; `inFlight` and
  `awaitQuiescence` are documented in the user guide.
- `TaskBatchResult.reportString()`: the batch report is the demo and troubleshooting main path.
- The queue classes staying public: the artifact boundary is closed and held by
  [ADR 0013](../adr/0013-standalone-blocking-queues-artifact.md).
- `ParId.value()`: the value type's only explicit accessor.
- `LeanCancellationException`: the observable exception type crossing user lambdas; half of the
  dual-exception policy.
- `TaskGroupResult.valuesResult()` (evaluated 2026-11-30 from `proposal:P0042`, maintainer
  decision): the non-throwing data branch keeps the stored cause and adapts to Guava through
  `ImmediateResult.asFuture()`; `termination()` plus `valuesOrThrow()` offers neither without a
  try/catch, so the single-path benefit does not pay for the lost capability.

Later removals (2026-11-29 note): several items above left the public surface after this
evaluation through their own decisions, so the "do not re-propose a removal" rule no longer
covers them. `Tuple2` (and with it the `Tuple2.of` testability reason) was replaced by keyed
`GroupValues` ("TaskGroup member values use keyed snapshots" below). `GroupValues.typeAt`/`typeOf`
were removed with the typed-key declarations in 0.4.0 (the one-shot TaskGroup contract,
[group-one-shot-api-refactor-codex.md](group-one-shot-api-refactor-codex.md) §2). The purge
runtime knobs and `purgePolicy()` were removed with automatic purge in 0.3.0 (Queues section
below). The standalone queue classes stay public but ship from the `blocking-queues` artifact,
not from core (Queues section below). The other
retained items still stand.

### Process-wide installation slot removed (2026-11-28, maintainer decision)

`ParRuntime.installGlobal(ParRuntime)` and `ParRuntime.global()` were removed. They stored one
runtime in a static slot that `close()` of the installed instance released. Reasons for removal:

- Nothing in the library read the slot. It was a service locator over a value applications
  already hold, so an application-owned field gives the same entry point.
- It tied every `close()` to static state and needed its own protocol: rejecting a closed
  instance, and undoing an install that raced `close()` of the same instance. A defect in that
  protocol once left the slot permanently occupied, and the closed-instance check stayed a
  surviving PIT mutant accepted as a residual limitation.
- The slot was shared by everything loaded by one class loader, so tests and shared containers
  had to coordinate its cleanup; the user guide already told tests and libraries not to use it.

Rejected alternatives:

- Keeping it and documenting it less prominently: the maintenance and lifecycle coupling stay
  whether or not users are steered away.
- Classifying it as a breach of the "no implicit state" principle in
  [first-principles.md](first-principles.md): that principle covers ambient execution context
  such as a current-group ThreadLocal. The slot changed no behavior and had to be read explicitly,
  so the removal rests on the cost reasons above, not on that principle.

## Observation and diagnostics

### Listener SPIs removed (v0.3)

`TaskListener` and `DeadlockDetectionListener` were removed; observations are returned as frozen
data and executor waits are read from `ParRuntime.executorWaitReport()`
([task-graph.md](task-graph.md)).

- Push listeners were rejected because one record had two delivery points with different
  attribution timing, Builder-registered SPIs with per-`Par` overrides are a library-invented
  concept next to Guava's future-plus-callback idiom, and a runtime-wide listener list is
  configuration invisible at the submission point.
- A `TaskFuture` timing triple for immediate callbacks (an unadopted variant): the record gives no
  reason for not adopting it. (Implementer's note: `Task` and `TaskFuture` are package-private
  since the synchronous exit, so the question has no public target today.)
- The request-scoped `TaskGraphObservationScope` and its report (the adopted variant), and the
  variants that deleted or kept `ParRuntimeDeadlockPolicy`: all removed in 0.4, because a request
  scope cannot see the cross-request cycle and its static queries ignored the policy and read
  `false` after close.

### Deadline-aware checkpoints and the in-task abort hook (2026-11-30, maintainer decision)

Landed in [interruption-contract.md](interruption-contract.md#checkpoint-waits): interruption is
supported but is not cancellation; blocking adapters wait at most the remaining deadline, wake
for other sources through a per-call interrupt window, and `Checkpoints.onCancellation` closes a
resource on cancellation. Rejected:

- Time slicing for adapter wake: slice size, wakeup cost, and condition semantics across slices
  all need care, and latency is bounded by a constant instead of the event.
- A timed adapter throwing when the deadline was the shorter term: a second exit path at every
  timed call site; the next checkpoint reports the cancellation anyway.
- An untimed adapter returning `boolean` for "deadline reached": the deadline is a cancellation
  and is reported as one.
- `onCancellation(Runnable)`, or `Runnable` and `AutoCloseable` overloads: a `Runnable` forces a
  try/catch around every checked close, and the two overloads make every no-argument lambda
  ambiguous. `AutoCloseable` makes passing the resource itself the shortest form.
- Throwing from `onCancellation` when the scope is already cancelled: two meanings for one
  situation, and a "may have run" case under a racing commit. .NET `CancellationToken.Register`,
  Kotlin `invokeOnCancellation`, and Go `context.AfterFunc` all run the callback at once instead.
- Running hooks on a dedicated executor: delivery becomes asynchronous for the one mechanism whose
  value is promptness, and the runtime gains a thread policy.
- `unregister()` returning whether the abort was prevented (Go's `stop()`): no use in the project;
  deferred until one appears.
- Removing the engine's cancellation interrupt: deferred; the windows make it a separate decision
  that touches no adapter.
- Renaming the `check*` adapters (for example `checkThreadJoin`): Guava's `Uninterruptibles` uses
  the same verb-plus-overload rule, and the receiver type is already in the parameter.

### JUL logging <a id="jul-logging"></a>

ADR 0014 (2026-11-08) kept `java.util.logging`. JUL worked on Java 8 without a provider,
printed warnings to stderr and preserved existing handler tests. A facade added a hard-to-remove
dependency and risked silent loss with missing or mismatched providers in either direction
across SLF4J 1.7 and 2.x. Removing logs entirely
would hide late failures and risk alerts. Applications owned bridges, loop prevention, formatting,
rolling and redaction.

Reopening depended on bridge burden, missing diagnostic capabilities, isolation or provider
selection. A migration needed Java 8 and class loader checks plus coordinated updates to tests,
Javadoc, user guidance and failure isolation.

The December review found no performance case for switching. Core logged only on failure or
risk paths. Forcing JUL to `ALL` added bridge overhead that Logback's `LevelChangePropagator`
could avoid. Spring Boot already bridged JUL. Per-task measurements belong in reports since even
a guarded log call still checks the level. The cost of configuring bridges in plain applications
ultimately justified [ADR 0017](../adr/0017-slf4j-core-logging.md), which covers the choice of
facade, fallback, providers, and delivery guarantees.

### Workload declaration and low-CPU screening <a id="workload-screening"></a>

[ADR 0016](../adr/0016-remove-tasktype-and-workload-fit-screening.md) removed `TaskType`, mismatch warnings
and low-CPU screening on 2026-11-24. It explains why the remaining signal did not justify the timing cost
and why partial removals failed. Earlier choices matter if screening returns.

**ADR 0008 (2026-10-27)** overturned v0.3's retention of `MIXED` and the queueing rules in
ADRs 0005 and 0006. `MIXED` behaved like `IO_BOUND`, the default invented an IO declaration,
and `CPU_BOUND` silently changed admission. Renaming the values to `COMPUTE`, `BLOCKING`
(including mixed work), and `UNKNOWN` forced old callers to choose `rejectEnqueue` explicitly.
Rejection handling stayed with the executor.

- Task and pool labels shared one optional enum and defaulted to `UNKNOWN` without inheritance.
  Removing both left no clue about hidden blocking. Either side alone missed wiring mistakes,
  mandatory answers invited guesses and splitting the change meant two migrations.
- A mismatch warning needed two known declarations. Pool size cannot reveal purpose because a
  core-sized pool may limit downstream load. Runtime screening looked for hidden blocking because
  authors may not know a dependency blocks. Socket reads can appear `RUNNABLE`, so sampling
  thread states misses them. CPU saturation cannot establish the reverse mismatch, and Java 8
  processor counts may ignore container quotas.

**ADR 0010 (2026-10-30)** replaced opt-in observation with always-on screening per entry.
Users rarely open a window for unsuspected blocking. Windows also needed sealing, overlap
rules and unbounded name tracking.

- The screen timed work only when the task or its entry declared `COMPUTE`.
  Universal timing paid for unusable data and random sampling
  distorted low-volume units. Per-unit thresholds missed blocking spread across many small units.
  Execution-time epochs prevented a long healthy history hiding regressions without a rolling
  timer or decay state. A sticky warning required comparing reports to see recovery.
- The screen capped unit attribution, counted overflow at the entry and reported drift separately.
  Mild local blocking could disappear in the aggregate. Mismatch warnings used entry and unit,
  since one warning per entry could hide later wiring errors. A summary at the cap made a
  suppression counter in the drain snapshot redundant.
- The designs called for review if JVM timing became too expensive or unavailable, warnings
  resisted calibration, users needed current state or more attribution capacity, or Java 8
  gained a reliable concurrency signal.

**Rejections that still constrain any reintroduced screen**

- Propagating a `Throwable` from the timing, `Error` included: it comes from diagnostic code, the
  totals were immutable values replaced by compare-and-set so a failure left no torn state, and
  propagating it would replace the execution's own result.
- Rethrowing `ThreadDeath` from the timing: a catch clause naming a class makes its declaring class
  fail to link when that class is absent, `ThreadDeath` is deprecated for removal, and
  `Thread.stop()` has thrown `UnsupportedOperationException` since JDK 20.
- Sharing state or a status with starvation observation: the two signals share no field, and a
  merged status forced an invented priority between them.

### Thread-pool starvation observation removed (2026-11-27, maintainer decision)

`ParRuntime.openThreadPoolStarvationObservation(Duration)`, `ThreadPoolStarvationObservationScope`,
`ThreadPoolStarvationReport`, and `ParRuntimeSnapshot.activeObservations()` were removed after
shipping in 0.4.0. The scope sampled registered `ThreadPoolExecutor` counters (pool size, active
count, queue depth, completed tasks) and reported `POTENTIAL_STARVATION` when a pair of samples one
interval apart showed every worker busy, queued work, and no completions. Reasons for removal:

- It watched work the library does not run. Its target was direct `execute` submissions, which
  record no wait; work admitted through `Par`, `TaskGroup`, and `TaskBatch` already has the exact
  executor wait graph ([task-graph.md](task-graph.md)).
- Executor metrics (Micrometer's `ExecutorServiceMetrics`, JMX, APM agents) export the same counters
  continuously and with alerting. The scope published only at close, so it could not alert on a
  request that never returned.
- Correct use needed a control thread separate from request workers (and from submission under
  `CallerRunsPolicy`), a window of several intervals, and handling of `SAMPLING_FAILED`, early-close
  `NO_ISSUE`, and sampling `Error` after publication. Forgetting to close it kept the runtime's
  services alive after `close()` and held `awaitQuiescence` false.
- Its counter-only signal had pool-wide false positives (slow library tasks count) and false
  negatives (empty queue with all workers blocked, zero-capacity handoff pools, partial worker
  deadlocks), so `NO_ISSUE` never meant healthy.

Rejected alternatives:

- Keeping it as an opt-in scope: opt-in did not remove its cost to everyone. The runtime kept a
  dedicated sampling scheduler, and `close()`, `inFlight()`, `snapshot()`, and `awaitQuiescence`
  each carried an observation term.
- Replacing it with a metrics binding (for example a Micrometer `MeterBinder`): it would add a
  dependency for gauges that existing executor instrumentation already provides.
- Harvested from the retired contract, binding any reintroduced pool sampler: thread-stack
  inspection instead of counters (Java 8 exposes no stable worker-to-wait-object mapping, and stack
  heuristics are version- and framework-specific); a general submit/wait wrapper, an executor
  decorator, a future wrapper, or an explicit wait-edge API to cover direct work (each creates a
  second execution pipeline against [extension-and-wrapping.md](extension-and-wrapping.md));
  automatic timeout close (it hides scope lifetime ownership); and a bounded close while a sampler
  still mutates evidence (it needs a separate publication protocol).

### Task progress reporting rejected (2026-11-15, user decision)

A task/batch progress API (live counts, percentage, an event stream, or heartbeats) is not added.
The user-facing record is in the [idea graveyard](../docs/en/design/idea-graveyard.md); the
supporting primary-source research draft (2026-11-12, committed under `design/analysis/` at user
request) is harvested into this entry and the graveyard.

- A synchronous scope has no outside observer: `map`/`runAll` return on the calling thread at
  settlement, so frozen terminal observations already answer "what happened", and a live stream
  only serves the asynchronous-watcher shape the library removes by design.
- Existing observation layers cover the real needs: terminal snapshots, the executor wait graph,
  and checkpoint cancellation acknowledgement, with pool-level no-progress left to executor
  metrics. A progress stream would be another mechanism needing subscription, replay, overflow,
  and observer-executor contracts.
- Progress is business semantics (what the total means, whether skips or retries count); the task
  code is the only user extension point, and publishing counters from inside it is strictly more
  accurate.
- The research also confirmed what the API would inherit: snapshot versus event stream versus
  liveness-evidence layering, retry attempt identity, and delivery-policy contracts — a surface
  disproportionate to a need self-served by wrapping.

Reopen only by explicit user decision.

### Executor boundary diagnostics: rejected shortcuts (harvested from `P0021`)

- No fixed pool for timeout actions: a blocked callback could starve later cancellations.
- No lazy preparation to save memory: it breaks the TTL capture point and the prepared-future
  identity.
- No blanket ban on normal `CallerRunsPolicy`: inline execution on saturation is documented JDK
  behavior; the misuse to fix is reading a silent discard after shutdown as a business timeout.

The remaining verification tasks are in [measurement questions](../verification/benchmarks/README.md#measurement-questions).

## Queues

- **Executor-owned admission (2026-12-18, rejection of `proposal:P0041`).** Moving refusal
  to registration could catch incompatible queues and remove repeated flags, but would still
  force every selected offer to fail even with a worker waiting. Splitting one pool into
  aliases cannot isolate capacity. Checking a flag at submission retains a second policy,
  while rejecting all buffering pools would exclude valid workloads. Core now leaves
  admission to executors ([ADR 0018](../adr/0018-executor-owned-queue-admission.md)).
  A direct handoff pool can grow or reject when no worker is waiting. It loses selective
  bypass on a shared queue. A historical wait cycle cannot establish a live stall, and a
  future sibling failure can release a wait after the last offer. Keep the
  [wait report](task-graph.md) diagnostic and the [batch window](sliding-window-refill.md)
  independent of queue admission.

- The queue boundary is held by [ADR 0013](../adr/0013-standalone-blocking-queues-artifact.md)
  (standalone artifact) and [ADR 0015](../adr/0015-blocking-queues-standalone-repository.md)
  (standalone repository); do not reopen merging the queues back into core in reviews, triage, or
  refactor proposals. History: the queues shipped with core from 2026-09 to 2026-11 under
  ADR 0006 (retired), which ADR 0013 superseded.
- The queue lifecycle's abrupt-close recovery model (ADR 0004, retired) was replaced by the
  draining-close model whose contract lives in the blocking-queues repository. Isolating queued
  elements at shutdown made the query channel report an empty queue that still held data, and that
  paradox forced a recovery channel; draining keeps queued elements consumable until the queue is
  empty, so no recovery channel is needed.
- Automatic cancelled-task purge (ADR 0003, retired) was removed from the main line in 0.3.0:
  queue cleanup belongs to the executor owner (`ThreadPoolExecutor.purge()` at the application's
  own maintenance boundary), and the coalesced-purge design is preserved on `dev/experimental`
  should it return.
- Resizable blocking queue experiment (three variants: condition, monitor, future-coordinated):
  removed on the v0.2 line; the removal commit called them exploratory and not referenced by the
  engine. None entered a contract. The removal commit names a preservation branch that does not exist; the
  sources were kept only on a local branch. A future
  implementation must answer, without relying on timing: which
  object makes delegate, capacity, and generation appear atomically related; where a waiter sleeps
  and how it learns its delegate was replaced; what keeps a reserved drain head valid against take,
  poll, remove, clear, iterator removal, and resize; what stays authoritative when replacement
  construction or a target callback fails; and whether any path takes the state coordinator and the
  structural lock in reverse order. Resize must keep `new contents + overflow == old contents` in
  FIFO order.

## Documentation and process

### Comment gates rejected (2026-10-09)

No check fails on runs of inline comments longer than N lines, no comment ownership rules C1-C4, and
no gate requiring every pointer to resolve.

- A line-length gate is bypassed for free: an empty line splits a long block into two compliant
  ones, and moving the text into Javadoc or `package-info` escapes a `//` scan entirely.
- The rules cannot be checked mechanically: "statement-level or design-level", "restates the
  adjacent code", and "the target really discusses the topic" have no decision procedure, and the
  only checkable limit contradicted the gate's own threshold.
- The migration conflicted with its own classification: most long blocks are race or ordering proofs
  that must stay on their statements.
- The benefit was unproven: about 12% fewer lines, and both reproduced defects were textual.

[ADR 0009](../adr/0009-comment-minimization-and-placement.md) later replaced only the refusal to
state qualitative comment principles; count, density, and length gates stay rejected. Do not
reopen comment gates in reviews, triage, or refactor proposals.

### Test comment cleanup discipline (harvested from `P0029`)

- Comment cleanup ships alone: helper refactors and sleep replacements are separate changes with
  their own verification, never smuggled into a wording pass.
- Deterministic interleavings are never rewritten for shorter text; moving or deleting a comment
  preserves every valid claim.
- Placeholder negative assertions are ruled against the real emitter and neighboring behavior
  assertions, not a historical audit's "intentional" claim.

The remaining verification tasks are in [test and static analysis follow-ups](../contributing/conventions.md#test-and-static-analysis-follow-ups).

### Annotations not adopted (`proposal:P0028`)

The annotation pilot added immutability, return-value, lock-ownership, and test-visibility
annotations. Not adopted: `@LazyInit` (the code has no lazy-initialization field pattern),
`@ThreadSafe` (it cannot prove cross-method protocols), and `@CompileTimeConstant`, `@FormatMethod`,
`@Var`, `@StrictlyNonNullGeneric`, `@WeakOuter`, `@ParametricNullness`, `@GwtIncompatible`, `@Beta`
(limited benefit; they are shaped by GWT, Android, Checker Framework, or Guava
compatibility constraints that this project does not have). Also not adopted: `@Contended` to
express races (it documents contention, not protocol), annotations as a substitute for local
correctness proofs, and package-level return-value checks taken to reduce comments
(harvested from `P0030`).

The pilot also rejected `@DoNotCall` for lack of a concrete forbidden-call surface. Scheduled
`adopt` overloads now provide that surface: use actionable diagnostics plus `@Deprecated` for
ordinary tooling, following Guava's immutable-collection precedent. The runtime guard remains
necessary without either tool. The static-type limitation and rejected runtime type check are
owned by the [adopted-future contract](task-group-adopted-futures.md).

### JSpecify null safety (v0.3)

Nullability moved from mixed JSR-305 and Checker Framework annotations, which had no compile-time
enforcement and only served IDE hints, to JSpecify enforced by NullAway with `OnlyNullMarked=true`.
`JSpecifyMode=true` (full generic, array, and varargs semantics) was deferred because NullAway's
support was still incomplete; JDK 25 already meets its javac threshold, so reopen it as a separate
increment when that support is judged complete.

### ADR condensation (2026-10-27)

ADR history text may be condensed: outdated non-decision content (implementation maps, type and test
catalogs, work plans, acceptance lists, examples, contract-style rules whose authority moved to
`design/`) is deleted, while the decision, reasons, alternatives, consequences, and reconsideration
criteria keep their original meaning. Reason: outdated text in the tree is executed by agents as if
it were current. The procedure is in [adr/AGENTS.md](../adr/AGENTS.md).

Zero symbol-search hits never declare an ADR invalid: a dated record is condensed or superseded by
a successor, not voted out by search results (harvested from `P0022`).

### Full-text archives retired (2026-11-04, maintainer decision)

The tracked archive directories for retired proposals, harvested analyses, review records, and
pre-condensation ADR text were deleted after their conclusions and rejection reasons were harvested
into this log, the owning contracts, and the ADR `History` sections. The maintainer's reason: only
the current view is needed, plus the reasons behind rejections; commit-hash references must go
because a changed hash forces chained edits. The implementer added two observations: repository-wide
searches surfaced obsolete contracts as if they were current, and links into frozen files needed
upkeep. Rejected: keeping the archives as frozen read-only trees, because those costs remain while
the harvested reasons already answer "why not".

### Process decisions: edit links, commit autonomy, proposal mechanism <a id="edit-link-policy"></a>

- MkDocs edit links follow the publishing branch: `edit_uri` stays `edit/main/docs/`. A per-branch
  value was rejected because the dev-to-main merge is a manual PR with no automation to flip it, and
  a missed flip would send outside readers' edit PRs to the development line. Rewriting it at deploy
  time was rejected because it needs a workflow change and hides the published value in the workflow.
- Commit autonomy (2026-10-29): adopted as the Autonomous Completion, delivery, review-stop, and
  permission rules in the root [AGENTS.md](../AGENTS.md). Rejected: a YAML autonomy policy and a
  sha256 evidence ledger (a second source of truth beside AGENTS.md and the runner configuration,
  with no consumer); a runner-owned local task inbox and state store (a maintainer issue with
  `agent/ready` already is the task description, and a new claim-and-resume path would redo the
  runner's reviewed guards); splitting the routing data out of `design/AGENTS.md` (it affects only
  unattended merges, which still need a human); a standing metrics table (no consumer).
- Proposal mechanism (2026-10-12): harvested into [proposal-lifecycle.md](proposal-lifecycle.md).
  No `harvest-proposal.py`, because placing and wording a harvest needs judgment and the
  existing gates already check the mechanical steps.

### TaskGroup member values use keyed snapshots (2026-11-08)

TaskGroup no longer exposes recursive `Tuple2` member shapes. `GroupValues` is the sole member-value
model, and `combine`/`combineValues` both receive that snapshot; `TaskGroupResult<R>` and the fluent
stage types carry only the terminal result type. This removes the arity-dependent public generic,
prevents a successful null member from being confused with an absent aggregate, and makes member
reordering a key declaration change rather than a nested accessor rewrite. The rejected alternative
was retaining a tuple-input overload or a `typedValues()` projection: it would keep two terminal
semantics and leave the recursive shape in the public API that this change is intended to remove.

### Rejections from session harvests (2026-10-01 to 2026-10-12)

- A live contract is not rejected because it changed often: co-evolution with the implementation is
  separate from documentation drift.
- Low adoption does not prove that the library has no users or poor quality.
- The adoption review deferred benchmark claims for lack of a downstream threshold. The
  [core benchmarks](../verification/benchmarks/README.md) now support local optimization
  decisions. A downstream budget still needs a representative workload.
- No community or compliance platform is built by default (reason not recorded).
- The CompletableFuture, async, or retry pipeline is not restored: the comparison with HKJ only
  confirmed the boundary between future settlement and execution exit.
- Branch or worktree deletion instructions found in historical sessions are not executed (reason not
  recorded).
- Listener-error diagnostics (`proposal:P0016`): a permanently pending report is not re-reported,
  since the re-entry deadlock behind it was fixed, and an internal error injection is not used as a
  natural public counterexample.
- Comment density and zero call sites are not evidence for deleting concurrency knowledge or
  public capability.

### Rejections from contract review records (harvested 2026-11-29)

These came from review and verification records that lived inside live contracts until the
contracts were condensed; the retained findings became rules in those contracts.

- A shared `SneakyThrow` test helper (batch settle attribution review): rejected because each test
  class in this repository holds its own private helper classes.
- Changing a directly cancelled member's group-level attribution from `GROUP_CANCELLED` to
  `MEMBER_CANCELLED` (2026-10 proposal defect audit, in that period's outcome vocabulary):
  rejected because `memberCompleted` commits the group cancellation before cascading, and the
  direct-cancellation and convergence tests required `GROUP_CANCELLED` for the group with
  `MEMBER_CANCELLED` on the initiating member. The current scope rule is in
  [task-termination-and-scope.md](task-termination-and-scope.md#scope-termination).
- A fused single-pass batch read (`proposal:P0007`): rejected because it regressed medium
  batches and failed reads in local measurements. A frozen successful batch already guarantees
  that every element succeeded. Reads can use that fact before collecting values. Other batches
  still select failures in input order without first collecting values. Remaining measurements
  are in [measurement questions](../verification/benchmarks/README.md#measurement-questions) (from `P0027`).

### Artifact verification discipline (harvested from `P0023`)

- A consumer must verify the artifact it claims to verify and distinguish a local build from a
  Central download; a same-name install must not hide a public-API mismatch.
- A release summary must reflect actual results; a successful deploy is not evidence that Central
  serves the same source tree. File existence, signature files, badges, or a CodeQL job are not
  verification.
- Rejected: rebuilding what already exists (snapshot publishing, API diff), writing the
  cache-overwrite guess as fact before confirming the mechanism, and any automatic deploy.

The remaining verification tasks are in [release checks](../contributing/operations.md#release-verification-questions).

### Agent workflow kept out of the repository (2026-12-05, maintainer decision)

The maintainer's skills, the refactoring-review engine, and the review benchmark CLI with its
contract (formerly `design/llm-review-benchmark.md`) live in a private workflow repository that
installs into checkouts through ignored paths. The repository keeps the rules and gates every
workflow must satisfy: `refactoring-review/`, `contributing/`, `verification/`, the scripts, and
CI. The benchmark's own decisions and rejected alternatives moved with its contract.

- Tracking the skills was rejected: it pointed every contributor at one workflow and forced every
  worktree to carry it.
- A committed hook for local extensions was rejected: each harness already reads an untracked
  local instruction file.
- Moving the refactoring-review rules with the engine was rejected: the engine reads them from
  the review base commit, which needs them tracked here, and other contributors benefit from them.

## Harvested analysis inputs

### Commit-date rewrite not pursued (2026-11-15)

The `design/analysis/date-rewrite/` drafts proposed re-dating the reachable commit history onto a
spread-out calendar (more active days, no daytime commits, holiday weighting), with a
development-history statistics report as background. The direction is closed as not needed; no
ref was ever modified.

- Rewriting dates invalidates every downstream hash: published branches would need force-pushing,
  tags re-creating, and published artifacts would desynchronize from source; the snapshot
  publishing gate reads the branch tip's UTC date.
- Independent review of the draft mapping returned a blocking verdict: ref/tag scope undefined
  (HEAD-only versus repository-wide), release commits not anchored to their calendar dates, and
  the recommended narrow scope already stale against the remote.
- The simulated pattern (bounded working windows, doubled holiday load) never occurred; the
  repository records delivery evidence as it happened.
- The mapping files are not kept: the scope drifts with every new commit, so any revisit
  regenerates them.

### Release-tree cleanup (2026-11-07)

The temporary `design/analysis/` drafts were removed before the `v0.4.0` release candidate.
Their conclusions are either already represented by the current contracts and decision entries,
remain as explicit proposals under `design/proposal/`, or are non-authoritative review and
marketing material with no product contract. The cleanup does not close or approve any proposal:
unresolved directions remain in the owning guides or their proposal files, while `ADR` and verification
records remain the durable history.

Historical observations are not current defect evidence, and a carried item is not approved work.

| Input | Where its conclusions went |
|---|---|
| Core concept, source-only, and contract-informed audits (2026-10-04, 2026-10-06) | Runner interrupt handoff, refill thread, terminal submission, negative clocks, and log recovery are fixed in the current contracts. Public API counter-evidence went to `proposal:P0002` (its token consolidation landed in the cancellation model; its `valuesResult` candidate, split out as `proposal:P0042`, was rejected: see "API surface reduction: retained after evaluation"); executor lifecycle and wrapper identity to [measurement questions](../verification/benchmarks/README.md#measurement-questions) (from `P0021`); internal protocol candidates to `P0006` (deferred); documentation items to [documentation follow-ups](../contributing/documentation.md#documentation-follow-ups) (from `P0022`) |
| Core enhancement and design opportunity reviews (2026-10-06, 2026-10-08) | Request cancellation landed as `cancelOn`; shared budget is `P0004` (deferred), subtree confirmation `P0005` (deferred), drain diagnostics `P0008` (deferred), named terminal input `P0009` (deferred) |
| Documentation, doc-value, and decision-brief audits (2026-10-08, 2026-10-09) | Concrete defects fixed (see the proposal defect audit row below); remaining maintenance in [documentation follow-ups](../contributing/documentation.md#documentation-follow-ups) (from `P0022`). Reduction verdicts from an audit do not decide for the maintainer |
| Proposal defect audit, `P0001`-`P0019` (2026-10, formerly `confirmed-proposal-defects.md`) | Only reachable failures or contradictions of active contracts were fixed. Landed: interrupted-caller failure reads (`P0014`, [interruption-contract.md](interruption-contract.md#state-query-methods)); the TIMEOUT listener registered before the redundant-bind skip (`P0015`, [task-group-cancellation.md](task-group-cancellation.md)); null-mapper rejection before admission (`P0010`, [task-group-submission.md](task-group-submission.md#batch-call-arguments)); recipe, IO-teaching, and test-name fixes (`P0011`, [extension-and-wrapping.md](extension-and-wrapping.md#self-wrapping-rules) and the naming convention); obsolete pointers and caller-responsibility Javadoc (`P0012`, [ADR 0012](../adr/0012-contract-and-implementation-comment-layers.md)); the snapshot summary distinguishing gate from deploy (`P0018`, Current Development Line in operations); `P0016` (report-listener error diagnostics) landed in the request-level task graph and its rule ended with that mechanism when `proposal:P0026` replaced it (the executor wait graph announces off the admission thread and keeps no report listeners), and `P0019` as `ImmediateResult.fold`/`successful()`. `P0003` was already fixed in the baseline. The other proposals were deferred as new capabilities or for lack of a measured failure; their entries are above, with remaining directions in [measurement questions](../verification/benchmarks/README.md#measurement-questions), [documentation follow-ups](../contributing/documentation.md#documentation-follow-ups), [release checks](../contributing/operations.md#release-verification-questions) and [test and static analysis follow-ups](../contributing/conventions.md#test-and-static-analysis-follow-ups) (from `P0021`-`P0023`, `P0027`, `P0029`, `P0030`) |
| Comment and Javadoc audits (2026-10-09) | Gates rejected above; layering in [ADR 0012](../adr/0012-contract-and-implementation-comment-layers.md); test remainder in [test and static analysis follow-ups](../contributing/conventions.md#test-and-static-analysis-follow-ups) (from `P0029`). Comment density and zero call sites are not evidence for deleting concurrency knowledge or public capability |
| Task-graph snapshot and convergence-lock drafts (2026-10-27) | Both implemented. Rejected: inlining TTL capture-replay-restore into `ScopedCallable` (it would hand-write the TTL contract and lose the `TtlEnhanced` marker) and letting `Transmitter.registerThreadLocal` manage `TaskExecutionContext` / `SubmissionScope` (both deliberately do not cross threads; automatic replay would let an inner task inherit the outer context) |
| Over-design analyses (2026-09-28, 2026-10-02) | Landed deletions include task-side cycle queries, the label-graph fallback, the resident refill thread, `ActionGate`, executor tags, and forwarding layers. Internal F6-F8 residue is in `P0006` (deferred) |
| Session issue candidates (2026-10-10) | The two-read contradiction exists only on package-private live types, while the frozen `ImmediateResult` is consistent, so it is not filed |
| Kimi review of the 0.3.0 snapshot and the follow-up verification (2026-10-14) | Handled by issues #45-#47 and #49; the throwing-`Function` item was rejected above; the residue is [documentation follow-ups](../contributing/documentation.md#documentation-follow-ups) |
| OpenTelemetry sessions (2026-10-09/10) | Unexecuted SDK and agent verification is `P0013` (deferred). Withdrawn as unproven: "the agent works everywhere", "propagation always duplicates spans", "OTel necessarily violates TTL I3" |
| PR #56 reland branches | The checkpoint `TIMEOUT` escalation gap was reproduced and fixed in [task-group-cancellation.md](task-group-cancellation.md); the RUNNING-clock fallback is a new policy choice in `P0020` (deferred), not a proven defect. Failure-read and interruption regressions were fixed in [interruption-contract.md](interruption-contract.md); a single classification carrier remains a `P0006` (deferred) candidate. The O-13/O-14 teaching items (empty `failedTaskResult()` for a pure timeout, ambiguous `FAIL_FAST` history) are in [documentation follow-ups](../contributing/documentation.md#documentation-follow-ups) (from `P0022`) with current semantics kept |
| OSS audits (2026-10-09) | Adoption path in `P0017` (deferred), artifact verification in [release checks](../contributing/operations.md#release-verification-questions) (from `P0023`). The session harvest above covers benchmark scope. `closeAndAwait` only joins two existing steps without removing a failure mode, so no new API |
| SSOT audit, question 2 (2026-10-29) | MkDocs `edit_uri` stays `edit/main/docs/`, because the site is published only from `main`. See [why deploy-time rewriting was rejected](#edit-link-policy). |

### Completed Error Prone cleanup (proposal:P0003)

The warning batches were addressed. The historical warning list is closed.
Use the [diagnostic guidance](../contributing/conventions.md#error-prone-triage) for new warnings.

## Deferred questions <a id="deferred-questions"></a>

These IDs are retired. The questions remain open. Check the relevant live contract
and [proposal lifecycle](proposal-lifecycle.md) before reconsidering any of them.

### Execution lifetime and diagnostics <a id="execution-lifetime-and-diagnostics"></a>

- **proposal:P0004 • Shared root budget.** Revisit if independent synchronous roots
  repeatedly translate a single end-to-end budget by hand. Direct coordination already
  serves one pipeline. Explore an explicit read-only value carrying its monotonic clock
  domain. Take the earliest of local, inherited and shared deadlines. Test exhaustion
  before submission through token binding. Mixing wall time with monotonic time makes
  comparisons invalid, and passing zero to a client may request an infinite wait.
  Resolve cross-runtime clock compatibility before prototyping. Keep the budget
  separate from mutable cancellation ownership. The sketch was never compiled.
  Test cancellation while time remains and race cancellation with budget expiry.
  Define the winning event and preserve caller interruption and exit guarantees.
  A shared budget must not retain tasks, resources, callables or futures.
- **proposal:P0005 • Descendant exit.** Revisit when a caller must safely release a
  resource shared with descendants after a parent exits. Register before eligibility
  and prove registration closes and descendant writes are visible to the observer.
  A child snapshot or a momentarily empty count misses later registration. Race
  registration with parent exit and cancellation under one bounded cleanup budget.
  Preserve the separate meanings of direct exit confirmation and future settlement.
  Prototype with existing exit signals. Escaped threads and asynchronous I/O fall
  outside the proposed guarantee. Changing the default wait requires latency
  migration guidance. The protocol was never verified.
  Release exited descendants’ values, exceptions, closures and tracking trees.
  A tracking record that keeps the resource alive defeats the safety goal.
  Reject post-return polling handles and unbounded joins because they undermine
  the synchronous scope boundary and its bounded cleanup guarantee.
- **proposal:P0008 • Drain diagnostics.** Revisit if operators cannot identify a
  stuck run from aggregate counts. Count signals in their actual units. Consider
  bounded on-demand data with totals and truncation. Keeping callables, exceptions,
  results or a history index can pin application objects. Sampling threads and
  listener APIs add lifecycle costs. Only the existing quiescence protocol can
  establish safe shutdown.
- **proposal:P0020 • Deadline attribution.** Revisit on evidence that a late or
  absent timer causes misleading attribution while the token is still running.
  The committed timeout escalation fix does not settle this policy. Use controlled
  token clocks and compare real cancellation with elapsed time alone across batch,
  group and terminal, nested and independent budgets, and unexpired controls.
  Distinguish external cancellation, self-thrown cancellation or interruption and
  business timeouts. Throwable type alone cannot establish the winner. Preserve
  first-wins and document any monitoring migration.

### API and implementation choices

- **proposal:P0006 • Shared execution protocol.** Revisit on demonstrated drift in
  batch and group activation or cleanup. Start at shared submission machinery.
  Preserve batch order and windowing, group names and types, and separate future
  settlement, exit, observation publication and runner handoff. A public bridge
  or union of options would expose incidental differences. Class length alone
  cannot justify consolidation. If unifying terminal classification, preserve the
  settled outcome rather than rereading a token at freeze time. Replacing the
  timeout scheduler needs separate review of Guava completion ordering.
  Recheck the F6–F8 candidates against current code. Compare MultiTaskContext and
  token deadlines before consolidating storage. Test whether two factories can
  replace UnitSpec and Resolution setters for batch and group. Recount FutureInspector
  callers and compare both observation-scope lookups. A lightweight convergence
  record could retain outcome, first failure, identity and settlement time until
  final snapshot creation. Keep independent member deadlines in group orchestration.
  If submission uses only `execute(preparedFuture)`, check whether ExecutorRuntime
  can keep the supplied ExecutorService directly. Removing `listeningDecorator`
  is viable only if submission still honors the chosen wrapper and preserves
  Guava future support.
- **proposal:P0009 • Dynamic terminal inputs.** Reopen for a concrete consumer
  with a schema unknown at compile time. Typed keys address stable schemas and
  same-type reordering. String lookup validates at runtime. Reuse GroupValues
  and the prepared terminal, retain typed combine and use a distinct name to
  avoid ambiguous lambda overloads.
### Integration and adoption <a id="integration-and-adoption"></a>

- **proposal:P0013 • OpenTelemetry.** Require a concrete integration gap before
  adding core dependencies or a decorator API. Test pinned SDK and agent versions
  separately. Check full context propagation, nested parent selection, span creation
  and metric consumption independently. Reuse the existing preparation and
  cancellation path. Close scopes on the opening thread and end task spans at
  execution exit. Executor advice alone proves neither span creation nor universal
  executor coverage. Check baggage and parent identity for initial and refill
  work, members and both terminals. Run the agent in its own JVM and test
  thread reuse for leakage. The original SDK and agent plans were unverified.
  Force event-driven refill and terminal submission, direct and caller-runs paths,
  prestarted and late workers, scheduler and timeout actions. Assert exact span
  counts. A cancelled or skipped input that never starts produces no execution span.
  Compare instrumentation on and off for standard pools, Guava adapters and custom
  executors. Check registered executor identity and queued Runnable identity separately.
  Verify discard policies are still rejected and cancellation and window bounds hold.
  Test manual `Context.taskWrapping` separately and avoid it as a default
  registration example. Only recognized TTL wrappers can be unwrapped. An opaque
  wrapper can hide the underlying policy even when span parenting works.
- **proposal:P0017 • Adoption.** Revisit on concrete first-use or contributor
  friction. Run stable examples against downloaded artifacts with matching sources,
  verify runtime and borrowed pool shutdown and show contributors their branch
  and checks. Compare virtual threads, structured scopes and bounded cleanup
  separately. Local installation cannot demonstrate availability, and star counts
  cannot establish usage. Check the [public entry points](../contributing/operations.md#public-entry-points).
  Adoption alone does not justify a 1.0 release, a community platform or reopening
  benchmark, queue and comment rules.

### Historical probes requiring fresh verification

The October 2026 probes used JDK 25 with production targeting Java 8 and tests
targeting Java 11. Neither had PIT or adversarial verification.

- **Kernel surface (P0006).** Removing test-only access and transitive helpers left
  44 public type signatures unchanged but broke compilation in 31 of 93 test files.
  Production compilation alone missed stale Javadoc links and test-only race coverage.
  Rebuild the caller inventory, run doclint, Error Prone and NullAway, and map each
  test to a supported path, equivalent fixture, retained seam or justified removal
  before changing the scope-exit contract. Check callable release, cancellation
  cascades throwing errors at a barrier, retained group membership, close obligations
  and runner handoff explicitly. The second probe omitted static analysis and did
  not redo the test classification.
- **Blocking adapters.** After a swallowed interrupt, raw timed polling could
  outlive cleanup. A checkpoint before the wait plus flag restoration and cause
  preservation, the generic prototype and the existing latch adapter all avoided
  that outcome in the probe. Revisit a generic operation only for uncovered waits.
  Compare polling, permits, locks and barriers. Timed Future.get widened checked
  exceptions, overloaded references needed lambdas and direct duration conversion
  could overflow where adapters saturate. Decide which sleep overloads survive.
  Removing published adapters would require a migration for both languages,
  tests, examples, exception messages and interrupt handling. Keeping both
  families without a selection rule leaves callers guessing.
- **Deadline documentation.** Check the final saturation review and whether public
  groups can return the no-deadline sentinel described by TaskGroupResult.deadlineNanos().
  The overflow probe returned Long.MAX_VALUE minus one for an explicit timeout.
