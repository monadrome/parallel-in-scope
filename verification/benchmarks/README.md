# Core performance benchmarks

Use [JMH](https://github.com/openjdk/jmh) to compare the same workload across two revisions.
From the repository root, use JDK 25 for both Maven and `java`.

```bash
mvn -Pbenchmarks -Dmaven.test.skip=true -Dmaven.javadoc.skip=true clean package
jar=verification/benchmarks/target/benchmarks.jar
java -jar "$jar" -lp
java -jar "$jar" -foe true -prof gc -rf json -rff verification/benchmarks/target/results.json
```

The profile builds core and the executable benchmark jar together. It keeps JMH, its annotation
processor and the shading plugin out of the normal build and the published library. CI runs
each case briefly to catch broken setup, execution or teardown. Shared runners vary in load,
so CI ignores the scores. A stopwatch assertion in a unit test would also include JVM startup
and compilation effects.

## Choose the operation

| Benchmark | One operation | What stays outside the measurement |
|---|---|---|
| `ScopeBenchmark.map` | Map a nonempty batch with an identity function, wait for the frozen result and call `orThrow()` | Inputs, options, runtime and executor creation |
| `ScopeBenchmark.runAll` | Declare and run a fresh two-member group with trivial tasks and call `orThrow()` | Keys, runtime and executor creation |
| `GroupLookupBenchmark` | Read one member from a frozen group by name or declaration key, rotating through all positions | Group execution, construction of keys and equal but distinct query strings |

Scope scores are microseconds per **whole scope**. `DIRECT` runs tasks inline. `FIXED` includes
handoff to a four-worker pool shared by all JMH callers. `parallelism` sets the per-batch
window and `-t` sets the number of callers. Lookup scores are nanoseconds per read, including
advancing the caller's cursor. `resultByName` and `resultByKey` read `TaskGroupResult`.
`valueByName` reads `GroupValues`, a separate snapshot with a different lookup path.

```bash
java -jar "$jar" 'ScopeBenchmark.map' -foe true -p execution=FIXED -p size=32 -p parallelism=1,4 -t 2
java -jar "$jar" 'GroupLookupBenchmark.resultByName' -foe true -f 3 -prof gc
```

## Compare revisions

1. Keep benchmark sources and parameters identical. Save each jar and JSON file outside
   `target/` before rebuilding. Record the revision, CPU, JVM, heap settings and command.
2. Run on the same idle machine, alternating baseline and candidate. Keep warmup and forks
   enabled. Compare matching rows, units, variation across forks and `gc.alloc.rate.norm`
   (bytes allocated per operation). Rerun a small or noisy difference before acting on it.
3. Confirm the change with correctness tests. These synthetic successes isolate framework
   overhead. Use a representative downstream workload for latency budgets, failures or
   resource-retention claims.
