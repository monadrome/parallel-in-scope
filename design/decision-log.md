# Open questions and proposal dispositions

For current behavior, find the [contract that owns the invariant](AGENTS.md#invariant-owners).
For a former ADR number, use the [owner lookup](#former-records) to reach that contract.

- To revisit an idea, check [what would justify reopening it](#deferred-questions).
- To repeat an experiment, check [what the historical probes left unverified](#historical-probes).
- To allocate a proposal ID, check [retired IDs](#proposal-dispositions) and the [numbering rules](proposal-lifecycle.md).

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
  Compare `MultiTaskContext` and token deadlines before consolidating storage. Test whether two factories can
  replace UnitSpec and Resolution setters for batch and group. Compare both
  observation-scope lookups. A lightweight convergence
  record could retain outcome, first failure, identity and settlement time until
  final snapshot creation. Keep independent member deadlines in group orchestration.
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

## Historical probes requiring fresh verification <a id="historical-probes"></a>

The October 2026 probes used JDK 25 with production targeting Java 8 and tests
targeting Java 11. Neither had PIT or adversarial verification.

- **Kernel surface (P0006).** Removing test-only access and transitive helpers left
  public signatures unchanged but broke test compilation.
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

## Proposal dispositions <a id="proposal-dispositions"></a>

Keep retired IDs visible for [numbering](proposal-lifecycle.md). Landed
proposals already identified in their contracts need no entry here.

| Topic | Disposition |
|---|---|
| Batch reads · `proposal:P0007` | The original fused pass slowed medium batches and reads of failed results. [Measure again](../verification/benchmarks/README.md#measurement-questions) before relying on that result. |
| Group values · `proposal:P0042` | Keep `valuesResult()` for non-throwing access to the stored cause and Guava adaptation. A throwing read requires a catch to recover that information. |
| Source ownership · `proposal:P0031` | Closing returned values can double-close resources. See [adoption](task-group-adopted-futures.md#adoption-alternatives). |
| Async suppliers · `proposal:P0032` | [Adoption](task-group-adopted-futures.md#adoption-alternatives) covers work that already started. A second declaration would need another executor and context policy. |
| Queue refusal · `proposal:P0041` | Registration cannot reserve an idle worker. See [executor admission](task-group-api-and-options.md#queue-admission). |
| Report callbacks · `proposal:P0016` | The request listener disappeared with its report. [Runtime dependencies](task-graph.md) expose cross-request edges without callbacks. |
| Compiler checks · `proposal:P0003` | Warning cleanup complete. Apply [diagnostic triage](../contributing/conventions.md#error-prone-triage) to current warnings. |
| Source documentation · `proposal:P0024`, `proposal:P0028` | [Comment conventions](../contributing/conventions.md#comments) preserve local proofs. An annotation or length limit cannot establish a race argument. |

## Finding a rule from an older reference <a id="former-records"></a>

Use the number from a release or audit report to find the current rule.
For cancellation wiring see the [bind protocol](cancellation-propagation.md#bind-protocol).
For the <a id="edit-link-policy"></a>[site edit link policy](../contributing/operations.md#site-migration)
see release operations.

| Former ADR | Date | Topic and current owner |
|---|---|---|
| 0001 | 2026-07-26 | [Layered Cartesian Concurrency Testing](../verification/testing.md#concurrency-cases) |
| 0002 | 2026-07-26 | <a id="prepared-task-submission-p0006"></a>[Separate Task Execution and Future Lifecycle Enhancement](task-group-submission.md#prepared-submission) |
| 0003 | 2026-07-26 | [Cancelled-task purge](execution-future-simplification.md) |
| 0004 | 2026-08-22 | [Queue shutdown and draining](https://github.com/monadrome/blocking-queues/blob/main/design/draining-queue-contract.md) |
| 0005 | 2026-08-22 | [GlobalPar executor binding and global management](task-graph.md#executor-binding) |
| 0006 | 2026-09-14 | [Queue artifact ownership](../core/AGENTS.md#queue-boundary) |
| 0007 | 2026-09-29 | [Bind Before Submit and Borrowed-Thread Isolation](interruption-contract.md#borrowed-thread-isolation) |
| 0008 | 2026-10-27 | <a id="workload-screening"></a>[Workload declarations](task-group-api-and-options.md#admission-diagnostics) |
| 0009 | 2026-10-27 | [Comment Minimization and Placement](../contributing/conventions.md#comments) |
| 0010 | 2026-10-30 | [Workload screening](task-group-api-and-options.md#admission-diagnostics) |
| 0011 | 2026-10-31 | [Demo and verification consumer stay on JUnit 5 for Java 8](../verification/testing.md#test-runtimes) |
| 0012 | 2026-10-31 | [Contract and Implementation Comment Layers](../contributing/conventions.md#comments) |
| 0013 | 2026-11-07 | [Standalone publication of the general-purpose blocking queues](../core/AGENTS.md#queue-boundary) |
| 0014 | 2026-11-08 | <a id="jul-logging"></a>[Logging backend](task-group-api-and-options.md#logging) |
| 0015 | 2026-11-15 | [blocking-queues moves out of this repository](../core/AGENTS.md#queue-boundary) |
| 0016 | 2026-11-24 | [Remove `TaskType` and workload-fit screening](task-group-api-and-options.md#admission-diagnostics) |
| 0017 | 2026-12-05 | [Core logging goes through slf4j-api with no bundled provider](task-group-api-and-options.md#logging) |
| 0018 | 2026-12-18 | [Leave queue admission to the registered executor](task-group-api-and-options.md#queue-admission) |
