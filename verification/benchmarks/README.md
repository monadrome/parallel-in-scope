# Core performance benchmarks

Use [JMH](https://github.com/openjdk/jmh) to compare the same workload across two revisions.
From the repository root, build with JDK 25 and list the available operations and parameters.

```bash
mvn -Pbenchmarks -Dmaven.test.skip=true -Dmaven.javadoc.skip=true clean package
jar=verification/benchmarks/target/benchmarks.jar
java -jar "$jar" -lp
```

The opt-in profile builds the library and executable benchmark jar together. JMH, its
annotation processor and the shading plugin stay out of ordinary library builds and the
published artifact. CI runs each default case briefly to catch setup, execution and teardown
errors. It uses one JVM to avoid a process launch for each case and ignores all scores.
For a quick local check, run the same command as CI. Keep forks and warmup for measurements.

```bash
java -jar "$jar" -foe true -f 0 -wi 0 -i 1 -r 50ms
```

## Choose the operation

| Benchmark | Work measured | What to vary or inspect |
|---|---|---|
| `ScopeBenchmark` | Whole successful batches, terminal reductions, first-k successes, group declarations and execution, keyed combines and adoption | Batch size and parallelism, winners among 32 candidates, group size, already completed and pending sources |
| `OutcomeBenchmark` | Failure propagation, skipped or failed combine, quorum reached after a miss or no longer reachable, cancellation at admission or inside a task | Compare `FAIL_FAST` with `AWAIT_ALL`. A one-slot batch fails its first element. Group siblings can finish in either order. Most cases reuse a failure. `awaitAllBatch` also measures exceptions created by the mapper. |
| `AdmissionBenchmark` | One batch on a buffered pool or a saturated handoff pool | Compare queueing with abort and caller-runs policies. For direct handoff a fixture occupies the sole worker for the trial. |
| `RuntimeBenchmark` | Registration and shutdown with reused pools, empty scopes, nested batches and groups, deadlines, runtime and wait-graph queries | Nested calls inherit cancellation and deadlines across distinct pools. An already cancelled source exercises member cancellation. Setup records opposite waits sequentially for a stable cyclic report. `expirePendingSource` includes the 1 ms deadline and timer latency. |
| `ContextBenchmark` | TTL capture, replay and restoration in direct callbacks and a 32-element map | Vary live bindings. Registration callbacks reuse a snapshot from setup. Direct callbacks capture on every execution. |
| `ScopeInputsBenchmark` | Select, omit or replace one key in a saved snapshot (ns), or execute a group with two input policies (µs) | Vary the number of parent bindings. Audit selects one key. Statistics omits one and overrides another. Group timing includes submission and result reads. |
| `CheckpointBenchmark` | Cooperative polls, cancellation registration, cancellation propagation and blocking adapters inside a direct task | Each invocation runs 64 operations. JMH divides the scope cost among them. The queue case pairs put and take, the lock and permit cases include release. Timed calls use ready resources except for a zero-timeout condition wait. |
| `BatchReadBenchmark` | Success checks, failure lookup and rethrow, collecting values, timing observations, counting outcomes and formatting reports | Compare a successful snapshot with a batch whose last element failed under `AWAIT_ALL`. |
| `GroupLookupBenchmark` | Lookup by key, position or name, member timings, outcome counts and reports | Reads rotate through all positions. Name queries use equal, distinct strings. `failureCounts` has one failed member under `AWAIT_ALL`. |
| `ImmediateResultBenchmark` | Folding a result, creating its Guava future adapter and formatting diagnostics | Compare ordinary success, successful null, failure and cancellation. |

The execution cases use trivial tasks to expose framework overhead. Where a benchmark offers
`execution`, `DIRECT` runs inline and `FIXED` shares four workers across JMH callers.
`parallelism` limits each batch's window and `-t` controls simultaneous callers. Inputs,
options and runtime setup are outside the timed operation unless creating them is part of
the scenario. Each batch execution includes building a fresh draft and calling `runAll()`
or `raceK(k)`. Read benchmarks start with frozen results. Check the units on each row.

## Run a comparison

Start with a focused run. The full suite uses multiple JVM forks for every parameter
combination and can take considerably longer.

```bash
java -jar "$jar" 'BatchReadBenchmark.orThrow' -foe true -f 3 -prof gc
java -jar "$jar" 'ScopeBenchmark.map$' -foe true -p execution=FIXED -p size=32 -p parallelism=1,4 -t 2
java -jar "$jar" 'OutcomeBenchmark.awaitAllBatch' -foe true -p execution=DIRECT,FIXED -p failures=0,4,32 -p freshException=true,false -prof gc
java -jar "$jar" 'ContextBenchmark.mapWithContext' -foe true -p bindings=0,8 -prof gc
java -jar "$jar" 'ScopeInputsBenchmark.*One' -foe true -p bindings=3,32 -prof gc
java -jar "$jar" -foe true -prof gc -rf json -rff verification/benchmarks/target/results.json
```

`OutcomeBenchmark.awaitAllBatch` runs 32 independent elements with a window of four.
It includes declaration, execution, cleanup, freezing and checks of every outcome
and observation. Compare zero failures with a partial or complete outage.
Set `freshException=true` to include application stack construction. Reusing a
prebuilt failure isolates propagation overhead. Measure both executor types
separately because stack depth and concurrent execution change the cost.

1. Keep the harness and parameters identical. Save each jar and JSON file outside
   `target/` before rebuilding. Record the revisions, hardware, OS, JVM, heap settings and command.
2. Alternate baseline and candidate on the same idle machine. Keep warmup and forks enabled.
   Compare matching rows and units, variation across forks and `gc.alloc.rate.norm`
   (bytes allocated per operation). Repeat small or noisy differences.
3. Use a laptop to identify redundant work, allocations and scaling trends. Confirm scheduler,
   contention and timer effects on hardware and an OS representative of deployment. Use real
   workloads for service latency and throughput targets.
4. Verify semantics with the ordinary tests. Benchmark checks catch unexpected outcomes.
   A successful timing run cannot establish race safety, cancellation ordering or resource release.

## Measurement questions <a id="measurement-questions"></a>

Use these comparisons when evaluating changes to executor identity, preparation
or result reads (P0021 and P0027). Recheck the current implementation first.

- Repeat the wait-graph probe with one pool registered bare and TTL-wrapped.
  Two identities can hide starvation. Changing identity requires a contract decision.
- Before publishing preparation or sliding-window numbers, measure TTL capture,
  preparation retention, simultaneous timeouts, blocked logging and cancellation-dispatch latency.
  The window bounds neither total requests nor memory.
- Compare `GroupValues` lookup times with snapshot construction cost and retained memory.
  Groups with 32 or more members build one name-to-position map for both lookup methods.
  Typed reads also check key identity. Smaller groups scan the lists to avoid the table.
  Run `GroupLookupBenchmark.valueBy.*` with `-p members=2,31,32,128` to cover both paths.
  Include group execution and a full pass over the values when judging the trade-off.
  `TaskGroupResult` already uses its member map for named reads.
- Successful batches and groups derive counts from their size. Measure repeated
  `terminationKindCounts` calls on mixed outcomes before caching them.
- Measure the benefit of removing the second member-value fold and of
  precomputing results for frequent graph queries.
