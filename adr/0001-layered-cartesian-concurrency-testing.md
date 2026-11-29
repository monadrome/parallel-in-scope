# ADR 0001: Layered Cartesian Concurrency Testing

- Status: Accepted
- Date: 2026-07-26
- Decision scope: Concurrency test architecture
- Stability: stable
- Category: non-core
- Supersedes: None
- Partially superseded by: [ADR 0008](0008-tasktype-as-workload-fit-diagnostic.md) (`TaskType` as a
  declaration that never changes scheduling); [ADR 0016](0016-remove-tasktype-and-workload-fit-screening.md) (no workload
  declaration exists)

> Note (2026-10-27): the mechanisms under test changed after this record while the decision
> stands. Elements outside the initial window are no longer backed by placeholder Futures
> ([ADR 0007](0007-bind-before-submit-and-borrowed-thread-isolation.md)); the states the old
> `PLACEHOLDER` axis modeled — outside the window while earlier work is gated, and abandoned
> before admission — are still required. Automatic purge left the main line
> (ADR 0003, retired), and with it the purger layer and its
> threshold surface. The library's caller-thread fallback option was removed; inline execution
> now comes from the user's executor, such as a `CallerRunsPolicy` or a direct executor service.

## Context

The library coordinates task submission, executor admission, Future state,
cancellation propagation, timeout handling, context relay, sliding-window
progress, blocking queues, and cancelled-task cleanup. These mechanisms overlap
in time but do not share one authoritative state.

For example:

- `ExecutionPhase.RUNNING` means that a Future wrapper claimed `run()`; it does
  not prove that the task body received a CPU time slice.
- A cancelled Future does not prove that running work stopped.
- A cancellation signal does not prove that the corresponding Future is still
  physically present in an executor queue.
- A completion event may advance the submission window even when the completed
  task failed, while cancellation may stop that window.
- The library has no workload declaration; workload behavior is only a test
  axis ([ADR 0016](0016-remove-tasktype-and-workload-fit-screening.md)).

Tests organized only as isolated examples made these distinctions implicit.
Adding more examples without a feature model would increase test count without
showing which dimensions are covered, which combinations are meaningful, or
which state each assertion actually observes.

The test architecture therefore needs to support combinations of independent
dimensions while avoiding impossible or redundant global products. It also
needs deterministic control over concurrency boundaries and must leave
production defects unfixed during diagnostic testing.

## Decision

Concurrency tests SHALL use a layered feature model and construct cases from
constrained Cartesian products.

Small surfaces whose axes are independent SHALL use their full Cartesian
product. Cross-layer surfaces SHALL apply explicit compatibility predicates
before generating cases, excluding impossible combinations by named predicates
rather than executing meaningless cases. Tests SHALL keep observation planes
separate and assert only state that the fixture directly controls or observes;
an assertion about one plane SHALL NOT be used as indirect proof of another.

Fixtures SHALL be deterministic: every concurrency boundary a case depends on
has an explicit control, and correctness never rests on a timing guess. Each
local surface owns a small JUnit `@MethodSource` or `@TestFactory` generator,
and the suite SHALL NOT introduce a general-purpose concurrency test DSL unless
concrete duplication makes it necessary. A production defect that a new test
exposes during diagnostic work is reproduced and reported, not fixed, in that
work.

The observation planes, feature layers, predicate examples, case identity,
fixture rules, and defect procedure that apply this decision are in
[Concurrency test conventions](../verification/verification-integrity.md#concurrency-test-conventions).

## Alternatives Considered

### Continue adding isolated example tests

Rejected because examples do not make coverage dimensions, exclusions, or
cross-plane assumptions visible. Similar examples also tend to duplicate
fixtures without proving new behavior.

### Generate one unconstrained global Cartesian product

Rejected because most cross-layer combinations are impossible, redundant, or
too slow. A large green count would not imply meaningful coverage.

### Use pairwise generation for every surface

Rejected as the default because small high-risk surfaces are cheap enough to
cover fully. Pairwise selection remains acceptable for large cross-layer
surfaces after compatibility filtering.

### Depend primarily on randomized stress tests

Rejected as the contract suite because failures would be difficult to
reproduce and scheduler outcomes would become implicit inputs. Repeated stress
runs may supplement deterministic cases.

### Build a reusable concurrency testing DSL

Rejected because the current surfaces are expressible with JUnit generators,
latches, barriers, and standard executors. A DSL would add abstraction before
stable duplication exists.

### Use sleeps and timing margins

Rejected because timing is weak evidence for queue membership, task entry,
interrupt delivery, or condition registration. Explicit state controls provide
stronger and faster tests.

## Consequences

### Positive

- Coverage is expressed as named dimensions rather than raw test count.
- Boundary and policy differences are visible in generated case identities.
- Failures identify the observation plane and combination that diverged.
- Deterministic fixtures reduce scheduler-dependent flakes.
- Compatibility predicates prevent meaningless case multiplication.
- Product defects can be reproduced without silently changing production
  behavior.

### Negative

- Generators and fixtures require more up-front modeling than one-off tests.
- Full products can grow quickly, so every new axis requires an applicability
  and runtime review.
- Some negative asynchronous assertions still require a bounded observation
  interval.
- JVM scheduling itself cannot be modeled exhaustively or forced portably.

### Neutral constraints

- The decision changes test architecture, not public production APIs.
- Existing JUnit and Java concurrency primitives are sufficient; this decision
  adds no dependency.
- Test counts and verification results stay out of this ADR because they
  change over time. The generators live in the `*CartesianTest` classes.

## Reconsider When

- local generators duplicate enough behavior to justify a shared test utility;
- the number of valid cases makes full local products too slow for normal CI;
- a deterministic scheduler or model checker is adopted;
- production lifecycle contracts change the observation planes or compatibility
  predicates.

## History

Condensed on 2026-10-27. Removed: the per-value tables of each layer, the L10 purger layer and the
list of local Cartesian surfaces, the placeholder, caller-thread fallback, and purge compatibility
predicates, the deep test report path, and the implementation mapping to individual test classes.

On 2026-11-24, ADR 0016 removed `TaskType`. This record had said that `TaskType` is a declaration
about the work rather than evidence of what a task does, that it never changes scheduling, and that
it is an axis independent of workload behavior.

Condensed again on 2026-11-29. Removed from the Decision and moved without change of meaning to
the concurrency test conventions in `verification/verification-integrity.md`: the observation-plane
table, the L1-L9 feature-layer table (including the L1 row that ADR 0016 superseded), the
compatibility-predicate examples, the case generation and identity rules, the seven deterministic
fixture rules, and the four-step product defect procedure. The L8 row there gained a dated note that queue tests now
belong to the standalone blocking-queues repository (ADR 0015). The Decision keeps the choice and its
binding rules in summary.
