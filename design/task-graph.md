# Executor dependencies at admission

Each `ParRuntime` records which registered executors its nested calls depend on.
One request can contribute A → B and another B → A. The combined graph exposes that
relationship even when the requests never overlap. Historical source: `proposal:P0026`.

## Executor binding <a id="executor-binding"></a>

Build an immutable topology of unique `ParId` entries. Each `Par` binds one supplied
executor for its lifetime. Inject the chosen entry into the caller. Nested work
selects its own entry and inherits cancellation and budget through the parent
token. Keep per-call state off the entry.

During construction, an identity map lets aliases share one executor binding.
After construction, each entry in `ParRuntime.pars()` holds its binding. Tests
can inspect those bindings directly without keeping extra lookup maps alive
for the lifetime of the runtime.

Rebuilding the topology costs more than updating a shared registry. It isolates
registration and lookup across runtimes. The application still owns the supplied
executors. Before shutting down a shared pool, coordinate with all its users.
[Draining one runtime](task-group-lifecycle.md#runtime-quiescence) leaves other
runtimes free to submit work to the same pool.

Per-call names and implicit routing conflate lookup, identity and workload.
Two blocking clients can need separate pools. The runtime owns cross-entry
observations. [Prepared submission](task-group-submission.md#prepared-submission)
uses the registered executor, including its wrapper. Reflective unwrapping
cannot reliably establish identity through arbitrary decorators.

Keep the runtime in application-owned state. A static installation slot would
couple every close to process-wide lookup and make tests coordinate cleanup.
It also needs a protocol for installation racing with shutdown.

## Recording rules <a id="admission-points"></a>

A nested admission MUST record a directed edge from the structural caller's assigned
executor to each selected executor below. Registration is determined by reference
identity of the supplied object in the recording runtime. Multiple aliases of one object
MUST share one node. An independently registered wrapper is a separate node.

| Admission | Targets |
|---|---|
| `MappedBatch.runAll`, `MappedBatch.raceK`, internal `Par.submit` | The selected entry's executor |
| `CombinedBatch.runAll` | The batch and terminal executors |
| Group `runAll` | Each member and optional terminal executor, after successful preparation of the whole group |
| Adopted group member | Only the [declared producer](task-group-adopted-futures.md), even for an already completed source |

Declarations alone, top-level calls, missing or unregistered endpoints, group membership and data flow
into a combine MUST NOT add edges. A group preparation failure contributes nothing.
Window refills and eventual combine submission belong to the original admission.
The caller, rather than an element or member, depends on the combine. The batch can
therefore depend on B and select a combine on the caller's A, leaving A → B and A → A
even if an element fails and the combine never runs.

The graph MUST use the assigned executor even when a rejection handler runs a task
inline. The recorder MUST NOT inspect queues, count workers, classify starvation,
warn about a cycle or an opaque executor, or alter scheduling, results, cancellation
or deadlines. The executor owns [queue admission](task-group-api-and-options.md#queue-admission).
Visible discard policies, TTL double capture and inline combine safety have independent guards.

## Publication and lifetime

- The runtime MUST accumulate distinct edges for its lifetime, bounded by the square
  of the number of registered executor objects. A known pair needs no write, lock or
  target collection. No task, name, future, token or parent chain is stored with an edge.
- All new edges of one admission MUST appear atomically. A failed target read MUST
  leave the graph unchanged by that admission. A recording exception is reported
  through guarded asynchronous delivery. A handler MUST NOT run on the admitting thread.
- The writer reads all targets before attempting publication. If a concurrent writer
  wins, retry against the newer immutable version. Since edges only accumulate, the
  previously collected targets remain sufficient even when another writer added some.
  Each attempt copies the source index and just the changed caller's target set.
  Other sets are immutable and shared. Copying every pair before submission would
  consume the caller's budget in proportion to unrelated edges. Recording still
  takes time within the existing deadline, as does other admission work.
- `executorDependencyReport()` MUST return an immutable snapshot of one version, readable
  after close. The first read analyzes that version and subsequent reads reuse it.
  A racing read can finish on the old version. Its two views MUST agree, and later
  publications MUST NOT change it. A snapshot MUST NOT retain executor objects.
- `dependencies()` MUST expose each distinct directed pair once, including self-loops
  and acyclic edges. Both endpoints carry all registered aliases. List order does
  not describe chronology.
- `cyclicComponents()` MUST return the cyclic strongly connected components. A singleton
  qualifies only with a self-loop. Members follow first registration order, as do
  components by first member. Each component provides one concrete cycle in dependency
  order, with an implicit return to the first member. A larger component shows a cycle
  between distinct members even when its first member also has a self-loop.

## Limits and rejected alternatives

- **Keeping wait-oriented API names or aliases.** A successful inline call and a
  queued child that times out can both contribute A → A. The name
  `ExecutorDependencyReport` describes the selection both have in common. Use
  `ParRuntime.executorDependencyReport()` for the snapshot. Two public names for the
  same history would suggest a second, live view. Keep `cyclicComponents()` as a
  query on that history so callers need no graph algorithm of their own.

- **Predicting starvation or logging a warning for every new cycle.** A queue size and
  remaining capacity read separately can describe different instants. Even a perfect
  capacity observation cannot reserve a worker. Direct, handoff and opaque executors
  can participate in a dependency. Filtering them hid real selections. Applications
  can interpret the report using their executor policies and progress metrics.
- **Inferring blocking or refusing work.** An edge can precede rejection, inline
  execution or a skipped combine. Absence of a cycle says nothing about locks, direct
  executor submissions, undeclared producers or edges beyond the runtime's registrations.
  Tracking borrowed physical threads would require another propagation mechanism.
- **Per-request graphs, policy switches, static queries or time windows.** They lose
  edges across requests, depend on caller setup or obscure which runtime a read covers.
  Use a dedicated runtime to isolate a test. Declaring the topology in advance would
  duplicate call paths and drift as those paths change.
- **Per-task nodes or first-task witnesses.** Each execution has a fresh unit id.
  Repeated executor relationships outlive those units. The first task's name cannot
  explain later admissions. Keep attribution and the self-wait parent chain in the
  execution context. Labels alone cannot distinguish executor identity.
- **Enumerating every simple cycle.** Output can grow exponentially. One representative
  cycle and all individual edges preserve the topology with bounded output. Keeping
  a reachability set per executor also costs quadratic space on a sparse chain.
  Two iterative traversals find components with space linear in vertices and edges.
- **Eager analysis or a shared recording lock.** Both put work on the submission path
  before deadline binding. Readers can share the analysis of one immutable version
  without delaying writers. Logging on the timer thread could stall unrelated deadlines.
