# ADR 0018: Leave queue admission to the registered executor

- Status: Superseded
- Superseded by: [current rule](../design/task-group-api-and-options.md#queue-admission)
- Date: 2026-12-18
- Decision scope: ownership of queue admission and the core dependency on blocking-queues
- Stability: beta
- Category: non-core
- Supersedes: the core queue adapter and dependency in [ADR 0013](0013-standalone-blocking-queues-artifact.md)
  and [ADR 0015](0015-blocking-queues-standalone-repository.md), and the retained refusal
  option in [ADR 0016](0016-remove-tasktype-and-workload-fit-screening.md) and its warning
  example in [ADR 0017](0017-slf4j-core-logging.md)

## Context

The batch window controls the number of unfinished submissions. The executor controls
whether it can accept a command. A per-unit refusal flag crossed this boundary through a
thread-local and a queue adapter. It had no effect on ordinary queues. On a fixed pool
that had started every worker, refusing every offer could reject even the next item an
idle worker could have taken.

## Decision

Remove the core adapter, its submission context and the dependency on
`io.github.monadrome:blocking-queues`. General-purpose queues remain a separate project.
The [options contract](../design/task-group-api-and-options.md#scope-options) leaves
admission to the registered executor for batches, group members and combines.

## Alternatives Considered

- Keeping the flag as a no-op would silently buffer work callers expected to bypass the queue.
- A selective queue still needs a policy for each submission. Seeing a free worker reserves
  no capacity, and a waiting group may later cancel a queued sibling after another member
  fails. A queue cannot decide at offer time which of these waits will block progress.
- Keeping the adapter solely for capacity changes would duplicate the standalone queue.

## Consequences

Applications choose buffering or direct handoff when they build their pools. Users that
need dynamic resizing must depend on the standalone artifact directly. Using one handoff
queue per pool loses the ability to vary buffering per unit on a shared pool. Existing
executor rejection handling and wait diagnostics continue to apply.
