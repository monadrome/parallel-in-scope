# TaskGroup Design Contract: Observability and Concurrency Invariants

> This document constrains TaskGroup observation snapshots, executor dependency rules, and the group's
> concurrency invariants.

## 10. Task observation and Group telemetry

### 10.1 Member-level observation snapshots <a id="member-snapshots"></a>

Read [available snapshots](synchronous-scope-exit.md#public-results) through
`TaskGroupResult.members()` and `terminal()`. A missing snapshot cannot determine
whether execution exited. Each published snapshot carries these fields.

- success results and user exceptions (`result()`/`failure()`);
- submit/start/end timing: the submit reading is taken when the library prepares the task, so
  `waitTime()` covers a batch element's wait for a `parallelism` window slot and a terminal
  combine's wait for its inputs as well as executor queue time. Adopted members use
  [source timing](task-group-adopted-futures.md#adopted-exit). Apply the
  [skipped task rule](task-termination-and-scope.md#completion-layers) to library tasks
  cancelled before execution or rejected at submission. Both must remain visible in
  results and produce snapshots;
- flattened identity fields `taskName()`, `unitId()`, `taskIndex()` from the owning
  `MultiTaskContext`. The index is always zero for a group member;
- [the frozen task termination](task-termination-and-scope.md#single-attribution).

The Group correlates memberName with TaskExitObservation/results through the
`TaskExecutionContext` identity saved in MemberState; no new current-group context is needed.
TaskExitObservation exposes only flattened read-only fields; a member snapshot carries the
member's `unitId()` and a null `groupId()`, and its `taskName()` is the registered member name.

Rejected alternatives for the `TaskExitObservation` timing fields, which batches share:

- Leaving per-task timing to executor metrics: a batch element's `waitTime()` includes its wait for
  a sliding-window slot, which no executor-level timer sees, and registering a timing wrapper in
  place of the physical pool can hide its rejection policy.
- A boolean queue classification: `enqueued()` was removed for 0.6.0. It was `waitTime()` compared
  with a fixed threshold the library could change between releases, and it did not prove that the
  task sat in an executor queue. Callers compare `waitTime()` with a threshold they own.

### 10.2 Group-level completion observation <a id="group-completion-observation"></a>

The only public completion observation is the
[frozen return from `runAll()`](synchronous-scope-exit.md#decision-and-boundaries).
There is no group callback registration.

Historical attribution: `TaskGroupListener`/`TaskGroupEvent` were deleted with the v0.3 API
redesign. Rationale: future composition is the Guava idiom, the callback executor should be the
caller's choice, and the framework no longer holds and invokes user code; the original
listener's guarantees (exception isolation, not changing results, invoked only once) were taken
over by future semantics, and "no callbacks inside the group lock" and "no current-task
installation during callbacks" died with the framework no longer invoking listeners. The later
group-level completion Future and Guava callback forms were deleted together with the
synchronous exit — synchronous return makes "observe terminality before consuming" a structural
guarantee, so callback semantics are no longer needed.

### 10.3 Runtime result statistics

`ParRuntime.Builder.recordStats(String... names)` opts each built runtime into independent
cumulative counts. The builder MUST reject repeated configuration, nulls, blank names,
duplicates and the reserved name `other`. It copies the names immediately. Exact batch and
group names select fixed buckets, with all unmatched names sharing `other`. The empty list
therefore aggregates by kind. `ParRuntime.stats()` MUST throw when collection is disabled.

Each public `runAll` or `raceK` that produces a frozen result MUST
record it once before returning. Count nested calls separately, an empty result as one scope
and a combined batch as one scope. Count every logical member, candidate, element and declared
combine including skips, regardless of missing timings. Classify directly from frozen failure
and cancellation kinds. Only a successful plain batch or group guarantees all its elements or
members succeeded. A winning race can have both failed and cancelled candidates.
The scope exit label follows the frozen exit check. Add outstanding direct execution counts
by multiplicity. Later exits MUST NOT rewrite that evidence. No count for validation failures
or for subsequent result reads.

Statistics use independent additive counters. Updates from concurrent callers can interleave
and reads may sample a partial update. Read after joining all callers for settled totals.
Closing the runtime neither clears totals nor establishes that all callers have returned.
The observer MUST NOT retain user data, invoke registry code, alter quiescence, add a
scheduler or change cancellation and deadline decisions. The return path uses frozen data
after cleanup, outside admission and cancellation coordination. This costs a scan on races
and mixed results, with a bulk increment for all-success batches and groups.

Each scope MUST increment exactly one size range using the logical task count, including
skipped positions and any declared combine. The disjoint ranges are 0, 1, 2–4, 5–16,
17–64 and 65+. This bounds storage and distinguishes small fan-outs without recording input
sizes as unbounded labels. Runtime totals include the fallback, every kind and both task
roles. A scope with two outstanding executions adds one to `unconfirmedScopes()` and two
to `unconfirmedExits()`. Outcome totals include all reasons within the selected outcome.

The standalone Micrometer binder reads these counters and samples `ParRuntime.snapshot()`
for current admission, undrained run and unconfirmed run gauges. The last gauge counts runs,
while the cumulative exit counter counts executions. Default runtime identity is `default`.
Different runtimes in one registry MUST use distinct identities, including concurrent startup.
Reserve each name for the registry lifetime. Meter filters can deny every registration,
so checking for an existing meter cannot enforce uniqueness. Weak identity keys keep
this check independent of application shutdown. A composite shares each identity with all
attached children because Micrometer forwards the same series to them. A duplicate in one
child must not block an otherwise valid bind in a different child, even during startup.
Tentative per-registry reservations exposed partial state until rollback. Inspect the graph
before reserving, then check and claim all names together under one Guava monitor. Only
the private name table is accessed there. Registry calls and filters run outside it.
Once registration begins a failure can leave partial meters, so keep the names reserved
and discard the affected registry. The application
owns registry composition, filters, export and shutdown. Assemble the graph before binding
and keep it stable.

The binder MUST emit one series per outcome by default, with `reason=none` for successes
and `reason=all` for failed or cancelled outcomes. `withReasons()` returns a separate binder
that replaces those two aggregates with per-reason series. Keeping the tag keys identical
allows both modes in one registry under distinct runtime names. Emitting both levels would
double counts in queries that sum across reasons. Native reason detail is always available.
`pis.scope.size` uses a fixed `range` tag. Timing-enabled runtimes also expose the duration
families and task timing coverage counters described in the [meter table](../micrometer/README.md).
The binder MUST supply cumulative source values including calls before binding. Registry
implementations choose the reporting interval. A cumulative registry exposes totals while
a step registry reports interval changes and can return zero for a later idle interval.

A manual result recorder permitted omissions and duplicate counting. A listener SPI would
reintroduce callback delivery, lifetime and failure handling. Polling the live gauges alone
misses scopes that finish between scrapes. Unrestricted names would retain request identifiers.
The fixed buckets and additive counts avoid all four problems without exposing a metrics
backend in core.

### 10.4 Optional duration measurements

`recordTimings()` enables counts and durations. It MUST work alone or with a single
`recordStats(...)` in either order. A repeated timing request and a call to
`Counts.timings()` on a counts-only runtime MUST throw `IllegalStateException`.
Counts alone keep the bulk success path. Only timed runtimes scan successful observations.

For each returned scope, measure elapsed caller time from the terminal call through result freezing
and the included interval spent in the existing bounded cleanup phase. Stop at the frozen
outer result after admission release and before updating counters. The cleanup interval
starts with the shared grace budget, includes execution exit and publication barriers
(including the combine) and ends before freezing. A zero budget still incurs barrier checks.
Use the monotonic system clock for both intervals. The caller-local measurement MUST NOT
cross a worker boundary, start a second wait, read or change the deadline ticker, or
modify the grace budget. Calls that throw contribute no result timings.

Only a started task with a frozen exit observation contributes one paired sample of
`waitTime()` and `executionTime()`, including zero measured durations. Use the observation's
never-started convention of two zero start and end readings. Wait includes window and
combine input waits. An adopted future measures connection through settlement. Every
position without an execution interval MUST count once toward `untimed()` for its role.
A present observation with the zero pair MUST count as `neverStarted()`. An absent
observation MUST count as `missingObservations()`. Neither contributes a duration.
Missing publication alone cannot establish execution state. The binder MUST expose
both component counts alongside the total, each under a separate name to preserve
the existing aggregate and avoid double counting within one meter. Later publication MUST NOT change any sample or count.
A group omits missing observations from its map. A batch or race keeps null positions.
The shared position recorder counts missing group entries by comparing the declared
member count with the observation map size. It counts missing batch and race entries
as it visits each position. Both combine paths record the terminal separately so a
skipped combine contributes one outcome and one untimed task when timings are enabled.

For timed runtimes, a task with a full wait sample and an executor handoff MUST
also contribute one pair of durations. Split the wait at the monotonic clock reading
immediately before calling the executor. Preparation to handoff includes window
and combine input waits. Handoff to start includes dispatch, scheduling and context
setup. Both durations MUST include genuine zero samples. An adopted source has no
handoff and MUST keep its connection and settlement timings without either split sample.
Counts-only and disabled runtimes MUST NOT read the additional clock. The binder MUST
export both parts with the existing task dimensions.

The submission call can run a task inline, so reading the clock after it returns can
put the split after execution exit. Recording at preparation instead would hide the
window delay. Only a started execution needs the reading. The executor publishes
the reading to that execution and the existing observation barrier publishes its
final times. A skip can publish before handoff and needs no such reading. Reusing
the prepared command preserves executor identity, rejection handling and the single
execution claim. Wrapping the executor could hide its policy. A queue label would
imply a delay cause that the two readings cannot establish.

Use independent cumulative sample counts and floating-point sums of nanoseconds.
Floating point trades precision on large totals for range under concurrency. This supports
means and late binding. A live callback or backend-specific histogram would add coordination
or storage for quantiles even for applications that only need means.

### 10.5 Scope lifecycle metrics <a id="scope-lifecycle-metrics"></a>

`ParRuntime.Builder.recordScopeLifecycleMetrics()` MUST enable both result counts and
all timings. It accepts one explicit `recordStats(...)` and one `recordTimings()` in any
order. Repeating the lifecycle option or reading `runtime.scopeLifecycleMetrics()` without
it MUST throw `IllegalStateException`. Each runtime retains its own totals after close.
Group by `ParRuntimeStats.Kind` alone to bound storage independently of operation names.
Enabling the full set costs a scan of successful observations but lets operators compare
delivered and undelivered durations with one option.

Increment `started()` once at the common execution entry before admission. Earlier errors,
including errors consuming a group declaration, are outside this count. Preserve the
existing start time, including group consumption. A returned result, even a failure or
cancellation, contributes to `delivered()` through the existing result buckets including
`other`. A call that throws after entry MUST contribute no result and exactly one
`undelivered(stage)` sample. Use the primary exception's stage and the whole elapsed
caller time through recovery for `undeliveredDuration(stage)`. Its sample count supplies
the undelivered count. Keeping one source for each total avoids duplicate writes.

| Stage | Where delivery failed |
| --- | --- |
| `ADMISSION` | Entering the runtime |
| `STARTUP` | Preparing, binding, submitting or leaving admission |
| `DECISION` | Obtaining the logical decision |
| `CLEANUP` | Completing normal cleanup before freezing |
| `FREEZE` | Constructing the immutable result |

Count `cleanupAttempts()` once per scope that actually tries to reclaim resources on
exceptional exit, even if it only cancels an adopted future after refused admission.
Count `cleanupFailures()` once if recovery encounters a thrown failure, even when
suppression is disabled or several actions fail. Include errors cancelling connected
sources, interrupting running tasks and shutting down services the failing admission
actually claims. Token callbacks can fail before the future is cancelled. A successful
future interrupt cannot erase an earlier failure of a wait window, abort hook or
deadline release. Capture errors where they occur without retrying or changing
propagation. Observe only the target of the current recovery action, using a weak
reference to the caller. Follow the existing cancellation parents to find that
action on failure and when a cancelled task begins listener delivery. The winner
borrows the matching observer for that delivery and releases it on return or throw.
Include listener and executor failures on that caller. Immediate dispatch at
registration belongs to the registering caller, including when a different thread
settles the task between the pending check and listener insertion. Count each
affected scope once, including when several listeners fail. This includes a nested scope's abort when the outer caller runs
it synchronously. Scanning only the immediate members would miss this error.
Remove the observer when the action returns or throws.
If close wins during admission, retirement of the reserved services is recovery.
When startup succeeded, the first error leaving admission is the primary `STARTUP`
error. Only later cleanup errors count as recovery failures. Exclude earlier
connection errors, cancellation failures on other threads, no-op shutdown checks and
timeouts alone. An external cancellation can finish while the caller recovers. Only
the failure of the caller's own cancellation belongs to that recovery. An abort
registered after cancellation runs on the registering task and cannot overwrite
the caller's evidence.
Empty error handlers add no attempt. Recovery MUST NOT reclassify the primary failure.

`cleanupWaits(path, outcome)` counts completed pairs of checks on the `NORMAL` and
`RECOVERY` paths separately. Use the existing execution exit and publication answers
in that order, including at zero budget. True/true gives `CONFIRMED`, false/true
`EXIT_UNCONFIRMED`, true/false `PUBLICATION_UNCONFIRMED` and false/false
`BOTH_UNCONFIRMED`. Skipped or interrupted pairs without both answers add no sample.
Preserve the pair even if freezing fails. Later exit, publication or warning delivery
MUST NOT revise it. A wait can time out while the frozen result confirms all exits.

Apart from entry, collect facts on the caller and publish at exit after binding revocation.
Observation MUST NOT add waits, probe futures again, change cancellation, interrupt
restoration, exception propagation or the shared budget, or invoke registry code.
Independent reads can disagree during updates. The difference between starts and both
exit totals estimates outstanding calls without maintaining another live counter.

`ScopeLifecycleMetricsBinder` exports only [lifecycle meters](../micrometer/README.md#scope-lifecycle).
`ParRuntimeMetrics` retains its own meter set. Either binder may be used alone.
Allow one binding of each family for the same runtime and name in either order.
Apply the registry lifetime and composite reservation rules in §10.3 across both families.
A composite forwards its meters to children. A family bound directly to a child
does not create meters in the parent. Reserving a different family at the parent
for that same owner leaves both families visible in the child.

## 11. Executor dependencies <a id="group-waits"></a>

The contract of the executor dependency graph (nodes, dependency recording, detection and reporting of
cyclic strongly connected components, diagnostic publication) is in
[task-graph.md](task-graph.md). This section constrains only the Group side.

Group membership alone adds no edges.

```text
group
├─ member A
├─ member B
└─ member C
```

MUST NOT produce:

```text
A -> B
B -> C
fake-group-batch -> A/B/C
```

Rules:

- one `runAll` publishes its dependencies as **one set**. Inside a scoped task, the
  structural caller depends on all selected executors, including the combine and any
  declared producers. A top-level call records nothing.
- the graph MUST NOT add edges between members or from members to the combine. It MUST NOT
  invent a group node. Only Group telemetry records groupId/memberName membership.
- when a member callable invokes batch `runAll` or `raceK`, the existing
  `TaskExecutionContext.current()` makes that Batch the member's real structural child, and
  the member's assigned executor is the source of the dependency on the Batch executor.
- members on the same physical executor produce no self-loop merely for
  being in the same group;
- a Group whose preparation fails MUST NOT record any dependencies;
- recording MUST NOT change the Group's submission, cancellation, deadline, or
  results.

## 13. Concurrency invariants <a id="concurrency-invariants"></a>

The implementation must uphold, and tests must prove:

1. each memberName is declared at most once in one group declaration;
2. each callable executes at most once per submission;
3. a draft is single-use; the complete member set is frozen at once at submission;
4. once published, a Group's registry is complete and non-extensible, and every member owns a
   member future with a final terminal state;
5. executor rejection cannot leave a pending future; any failure thrown by a submission call
   (including an `Error`) MUST likewise end in a terminal future and MUST NOT leave one
   pending;
6. test [convergence](task-group-lifecycle.md#group-convergence) for duplicate callbacks
   and an `Error` during classification or cascade. Every task must count exactly once;
7. verify that the sole winner fixes one Group reason;
8. check one internal completion and one frozen return. Repeated reads must neither
   consume nor change the result;
9. delay one frozen task and check that the internal completion cannot precede it;
10. exercise cancellation winning the [claim](task-termination-and-scope.md#execution-claim)
    and verify that the callable never runs;
11. before any inline execution, all members already appear in the registry;
12. all ThreadLocal/TTL is restored on the normal, exceptional, cancelled, rejected, and inline
    paths;
13. exercise reentrant cascade and combine callbacks. Verify the
    [atomic update and publication order](task-group-lifecycle.md#group-convergence)
    without locks around classification or external calls;
14. the same member's `TaskTermination`, member result, and Group result are consistent;
    execution exit and logical termination are verified separately;
15. framework code holding a callback point in a Guava listener fan-out catches `Throwable`
    itself and establishes its invariants on both the "value written" and "value not written"
    paths: the fan-out catches only `RuntimeException`, so an escaped `Error` skips later
    listeners and the framework's own completion (futures pending forever, a barrier that never
    counts down). Logging on those recovery paths is guarded against a throwing logging backend,
    because convergence matters more than the diagnostic. A caller listener that blocks on the
    completion future from the convergence thread deadlocks; that risk is the caller's and is
    declared in Javadoc rather than designed around.
