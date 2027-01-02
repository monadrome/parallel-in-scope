# First Principles

Start here when evaluating a requirement, API, or mechanism. The design contracts apply these
principles to individual decisions. The [English](../docs/en/design/philosophy.md) and
[Chinese](../docs/zh/design/philosophy.md) design reviews illustrate them.

## 1. Starting points (axioms)

1. **Enforce what we know, diagnose what we suspect, and delegate what we don't control.**
   - **Enforce** guarantees the library can preserve across all allowed interleavings. A batch
     claims a window slot before each handoff, so it can enforce its `parallelism` limit.
   - **Diagnose** risks with evidence callers can inspect, explain, and test. A recorded wait
     cycle may span requests that never overlapped. It cannot justify rejecting a submission
     on its own.
   - **Delegate** each remaining decision to whoever controls it. Observing an idle worker
     does not reserve it. The application chooses the executor, which decides whether to
     queue a task.
2. **Structured concurrency is the ontology.** The lifecycle of concurrent work is bound to
   explicit scopes: when a scope closes, the results of its work are necessarily terminal, the
   library restores context and attempts bounded cleanup; executions ignoring interruption may
   still not have exited, and results must explicitly report direct tasks whose exit is
   unconfirmed. Terminality does not mean threads or resources have been released.
3. **The user's failure mode is forgetting.** Forgetting to wait, to cancel, to restore a
   ThreadLocal, to handle failure, to close. The library's value is making "forgetting"
   impossible (structural guarantees) or conspicuous (explicit declarations).
4. **Safety beats expressiveness.** Better not to offer a capability than to offer one that is
   easy to misuse; every new concept must justify its existence with "which class of error it
   eliminates".
5. **Stay close to JDK idioms.** The user's mental model comes from
   `ExecutorService`/`ListenableFuture`/`Stream`; the library only supplies the structured
   properties they lack, not a parallel universe.
6. **Keep failure and cancellation distinct.** Failure records what went wrong. Cancellation
   records why a stop was requested, even if the task is still running. Use the
   [frozen termination](task-termination-and-scope.md#single-attribution) when available.
   A throwable alone cannot establish either outcome. When an adapter loses this information,
   explain what remains observable and how to preserve the original result.
   The application decides which cancellations warrant an alert.
7. **Keep complexity proportional to the benefit.** Avoid introducing a complex mechanism
   for a marginal gain. A shared scope lifecycle can justify substantial internal complexity
   because callers learn one set of rules for cancellation and cleanup.

## 2. Derived core decisions

### Lifecycle

- A single submit boundary: a task set is frozen once and admitted uniformly — there is no
  partial registration or partial submission.
- Scopes are closeable (`Scope` suffix); data is only a carrier (`Context` suffix).
- Resource ownership is unique: `ParRuntime` owns its schedulers and internal services;
  business executors are owned by the user.

### Cancellation and deadlines

- Cancellation propagates down the token tree. Tasks keep their frozen attribution.
  Scope selection uses those outcomes and the scope's committed cancellation state.
- A deadline is an end-to-end budget: `min(own request, parent cap)`; no nesting level ever
  regains the full budget.
- Fail-fast is on by default: one failure cancels siblings — partial success usually costs
  more than starting over. A scope whose members are independent units of work declares
  `JoinPolicy.AWAIT_ALL`, which changes only when the outcome is decided, never how
  cancellation, deadlines, or attribution work.

### Context

- **Prefer explicit parameters, favor scoped bindings, and support transparent context propagation.**
  Pass a function's inputs directly. When several tasks and their callees need the
  same input, declare it once with a [`ScopeLocal` binding](task-group-lifecycle.md#scope-inputs).
  Integrations that already read `TransmittableThreadLocal` (TTL) values can rely on
  [per-task capture](extension-and-wrapping.md#scoped-task-snapshot).
- All thread bindings (TTL and `TaskExecutionContext`) are stack-wise
  install/restore, covering normal, exceptional, cancelled, rejected, and inline paths.
- No implicit state: no current-group ThreadLocal, no promise to propagate ordinary
  ThreadLocal/MDC.

### Results and observation

- Completion is an immutable snapshot; outcomes are data, and composite results are not encoded
  as exceptions.
- Observation records only real structural relationships: no fabricated dependency edges, no
  fabricated listener events.
- Internal completion callbacks (token state listeners and the Guava future listeners the
  library registers) fire at most once, isolate failures, and never run inside locks. No public
  listener SPI exists; callers observe through futures and snapshots. The one in-task exception is
  `Checkpoints.onCancellation`: a running execution registers an abort on its own scope, it fires
  at most once, it carries no outcome data, and it ends with the execution. It is cooperation,
  not observation.

### Mechanism reuse

- A single execution kernel (`TaskSubmissions`/`ScopedCallable`): new capabilities are
  parameterized reuse, never copies of the cancellation/phase/TTL implementations.
- Clear abstraction boundaries: Batch = homogeneous mapping, Group = heterogeneous coordination
  scope. Capabilities that don't fit the shape get their own concept instead of inflating an
  existing one.

## 3. Where convenience comes from

- Type safety is sunk into explicit type carriers (group members bind declaration and result
  reads with `TaskKey<T>`; member snapshots are addressed by key through `GroupValues`),
  avoiding repeated type specification and name-refactoring risk, and avoiding recursive
  generics as member count changes.
- Forced explicit choices make users think (timeout is one-of-two, no default timeout).
- Executors are registered once and referenced by name; users keep their lifecycle ownership
  and shut business pools down after the runtime drains.

## 4. Criteria for evaluating new requirements <a id="evaluation-criteria"></a>

Before choosing a mechanism, compare it with the simplest alternative that preserves
existing guarantees. What would callers or maintainers gain, and who would bear the
added complexity?

Ask in order; any "no" means redesign or reject:

1. Which class of user "forgetting" does it eliminate? (the reason to exist)
2. Can it be expressed by parameterizing existing mechanisms instead of adding a concept?
   (subtraction)
3. Do cancellation, deadline, and context restoration automatically inherit the structured
   semantics? (safety)
4. Does it introduce implicit state or a second execution pipeline? (consistency)
5. Can its failure shapes be expressed in the existing outcome vocabulary? (attribution)
6. Would it burst the abstraction boundaries? (the Batch / Group / future DAG division)

For a removal, identify the consumer that would lose a guarantee and what
replaces it. In particular, adapters preserve interrupt handling and Guava
composition, keyed and aggregate reads serve different failure policies, and
runtime queries let the pool owner diagnose and await shutdown. Reopen a
retained capability only when the reason for retaining it has changed.

Read the [subject contract](AGENTS.md) for the trade-offs behind a rule.
The [API trade-offs](../docs/en/design/idea-graveyard.md) show callers how to
handle needs that fall outside the library.
