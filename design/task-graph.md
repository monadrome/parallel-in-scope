# Executor dependencies at admission

Each `ParRuntime` records which registered executors its nested calls depend on.
One request can contribute A → B and another B → A. The combined graph exposes that
relationship even when the requests never overlap. Historical source: `proposal:P0026`.

## Recording rules <a id="admission-points"></a>

A nested admission MUST record a directed edge from the structural caller's assigned
executor to each selected executor below. Registration is determined by reference
identity of the supplied object in the recording runtime. Multiple aliases of one object
MUST share one node. An independently registered wrapper is a separate node.

| Admission | Targets |
|---|---|
| `Par.map`, internal `Par.submit`, `Par.raceK` | The selected entry's executor |
| `Par.mapAndCombine` | The batch and terminal executors |
| Group `runAll` | Each member and optional terminal executor, after successful preparation of the whole group |
| Adopted group member | Only the [declared producer](task-group-adopted-futures.md), even for an already completed source |

Top-level calls, missing or unregistered endpoints, group membership and data flow
into a combine MUST NOT add edges. A group preparation failure contributes nothing.
Window refills and eventual combine submission belong to the original admission.
The caller, rather than an element or member, depends on the combine. The batch can
therefore depend on B and select a combine on the caller's A, leaving A → B and A → A
even if an element fails and the combine never runs.

The graph MUST use the assigned executor even when a rejection handler runs a task
inline. The recorder MUST NOT inspect queues, count workers, classify starvation,
warn about a cycle or an opaque executor, or alter scheduling, results, cancellation
or deadlines. The executor owns [queue admission](../adr/0018-executor-owned-queue-admission.md).
Visible discard policies, TTL double capture and inline combine safety have independent guards.

## Publication and lifetime

- The runtime MUST accumulate distinct edges for its lifetime, bounded by the square
  of the number of registered executor objects. A known pair needs no write, lock or
  target collection. No task, name, future, token or parent chain is stored with an edge.
- All new edges of one admission MUST appear atomically. A failed target read MUST
  leave the graph unchanged by that admission. A recording exception is reported
  through guarded asynchronous delivery. A handler MUST NOT run on the admitting thread.
  Recording failures MUST keep the SLF4J category
  `io.github.monadrome.parallelinscope.ExecutorWaitGraph` so existing application
  filters still work. This preserves the routing guarantee of
  [ADR 0017](../adr/0017-slf4j-core-logging.md) across the internal class rename.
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
  This replaces the cycle-warning rule in [ADR 0016](../adr/0016-remove-tasktype-and-workload-fit-screening.md)
  and the corresponding warning examples in [ADR 0017](../adr/0017-slf4j-core-logging.md).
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
