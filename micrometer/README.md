# Micrometer runtime metrics

This Java 8 adapter reads cumulative runtime statistics and live gauges. It is built locally, outside the core reactor.
Install both artifacts from the repository root with JDK 25.

```sh
mvn -B -Dmaven.test.skip=true -Dmaven.javadoc.skip=true install
mvn -B -f micrometer/pom.xml clean install
```

Add the local artifact to your service alongside the library.

```xml
<dependency>
    <groupId>io.github.monadrome</groupId>
    <artifactId>parallel-in-scope-micrometer</artifactId>
    <version>0.7.0-SNAPSHOT</version>
</dependency>
```

Import [ParRuntimeMetrics](src/main/java/io/github/monadrome/parallelinscope/micrometer/ParRuntimeMetrics.java).
Configure the runtime once at startup. The application owns both the executor and the registry.

```java
ParRuntime runtime = ParRuntime.builder()
        .register(HTTP, httpPool)
        .recordStats()
        .build();
new ParRuntimeMetrics(runtime).bindTo(registry);
```

`recordStats()` groups all operations under `other`. To separate specific batch and group
names, use `recordStats("quote", "quotes")`. Matching is exact and case sensitive.
All other names still share `other`. Each configured name adds a full set of counters for
all four scope kinds, so use a short, fixed list. No task objects or request identifiers are stored.
Calls made before binding contribute to the native totals supplied to Micrometer.
A cumulative registry such as the example Prometheus registry reports the totals. A step
registry reports interval changes and can report zero in a later idle interval. Calling `stats()` or binding
without enabling collection throws `IllegalStateException`.

One registry can monitor several runtimes. The unnamed binder uses `runtime="default"`.
Give additional runtimes stable names, for example
`new ParRuntimeMetrics(background, "background").bindTo(registry)`.
Binding a family twice or reusing a name for a different runtime throws
`IllegalStateException`, including simultaneous attempts. A name stays reserved for the registry’s lifetime, even when filters
deny all meters or the application later removes them. With a composite registry, configure
its children before binding and bind at the root. Each name is reserved in all attached
registries. If an existing binding blocks the attempt, unused children stay available.
Keep that topology stable. Changes after binding are the application’s responsibility.
Configure service identity through registry common tags.
Reserve the `pis.` namespace and preserve labels when configuring filters. Keep the runtime
alive while the registry samples it. Treat any registration error as a startup failure.
A registry may already contain some meters if registration fails.

## Choosing what to export

The default binder reports success with `reason=none`. For failures and cancellations
it reports each outcome with `reason=all`. To investigate individual causes, use
`new ParRuntimeMetrics(runtime).withReasons().bindTo(registry)` at startup. This replaces
the two aggregates with detailed series. Native counts always retain the reason breakdown.

Add `recordTimings()` before `build()` for caller and task durations. It also enables
statistics when used alone. Timings cost a scan of the frozen observations on successful
scopes. The application can bind after work has started. No registry code runs on the
scope return path.

| Meter | What it measures | Additional tags |
| --- | --- | --- |
| `pis.scope.results` | Returned scope decisions | `outcome`, `reason`, `exit` |
| `pis.task.results` | Logical task outcomes, including skips | `outcome`, `reason`, `role` |
| `pis.execution.exit.unconfirmed` | Direct executions with an unconfirmed exit at return | None |
| `pis.scope.size` | One range per scope including any declared combine | `range` of `0`, `1`, `2-4`, `5-16`, `17-64` or `65+` |
| `pis.scope.duration` | Caller elapsed time including cleanup | None |
| `pis.scope.cleanup.duration` | Time at exit and observation barriers | None |
| `pis.task.wait.duration` | Preparation to start, including slot and input waits | `role` |
| `pis.task.pre.submission.duration` | Preparation to executor handoff, including window and input waits | `role` |
| `pis.task.dispatch.duration` | Handoff to execution start, including scheduling and context setup | `role` |
| `pis.task.execution.duration` | Start to exit, or connection to settlement for adopted futures | `role` |
| `pis.task.untimed` | Total of the two counters below | `role` |
| `pis.task.never.started` | An available observation marks the execution as never started | `role` |
| `pis.task.observation.missing` | No final observation was available at return | `role` |

All rows use `runtime`, `operation` and `kind`. The last nine require timing collection.
Each duration is a Micrometer `FunctionTimer` with a count and sum. Divide the sum by the
count for a mean over the same interval. Percentiles require separate instrumentation.
The other rows are function counters. Size ranges are disjoint. Elapsed time stops at
the frozen result. Equal nonzero start and end readings give a valid zero-duration sample.
A pair of zero timestamps is the observation API's marker for a missing execution interval.
A task without a timing contributes to its outcome and to `untimed`, and contributes no
duration sample. Missing observations can reflect delayed publication even after exit.
Use the exit counters for outstanding work. Compare `pis.task.untimed` with task results
over the same interval to see how many logical positions the timers missed.

For each started executor task with a final observation, the two parts add up to
`pis.task.wait.duration`. The split uses the instant just before calling the executor,
including when it runs the task inline. Adopted futures contribute only to the full
wait and execution timers. For groups mixing both kinds of work, use each timer’s
own count when computing its mean.

Check batch parallelism and combine inputs when pre-submission time grows. Check pool
load when dispatch time grows. A dispatch interval alone cannot prove queueing.
Compare both with request latency and downstream timings before increasing capacity.

| Binder | Prometheus series per operation | With timings |
| --- | --- | --- |
| Default | 70 | 152 |
| `withReasons()` | 154 | 236 |

Multiply by the number of configured names plus one for `other`, then add three runtime
gauges. With the default binder, `recordStats()` exports 73 series and
`recordStats("quote", "replica").recordTimings()` exports 459. These figures use the
[example Prometheus registry](../e2e/README.en.md) without filters.

## Scope lifecycle <a id="scope-lifecycle"></a>

Enable `recordScopeLifecycleMetrics()` on the runtime builder. This includes result
statistics and timings. To export lifecycle meters, import
`io.github.monadrome.parallelinscope.micrometer.ScopeLifecycleMetricsBinder` and call
`new ScopeLifecycleMetricsBinder(runtime, "background").bindTo(registry)`.
Use either binder alone or bind both in either order with the same runtime and name.
The one-argument constructor uses `default`. Binding without lifecycle collection throws
`IllegalStateException`.

Each name below has the prefix `pis.scope.lifecycle.` and the tags `runtime` and `kind`.
The binder registers 88 meters across four kinds regardless of operation names.

| Suffix | What it measures | Additional tags |
| --- | --- | --- |
| `started` | Calls entering execution before runtime admission | None |
| `delivered` | All returned results, summed over operation buckets | None |
| `undelivered` | Calls ending in an exception | `stage` |
| `undelivered.duration` | Whole caller time including recovery | `stage` |
| `cleanup.attempts` | Calls that attempted exceptional recovery | None |
| `cleanup.failures` | Calls with at least one recovery exception | None |
| `cleanup.waits` | Pairs of completed exit and publication checks | `path`, `outcome` |

The primary failure selects `admission`, `startup`, `decision`, `cleanup` or `freeze`.
For each path (`normal` or `recovery`), divide the sum of `exit_unconfirmed`,
`publication_unconfirmed` and `both_unconfirmed` by all four outcomes including
`confirmed` to get the timeout fraction. Use changes over the same interval and skip
empty denominators. A failed freeze can follow a completed wait. Cancellation alone can
require recovery without a wait.

## Live gauges

| Gauge | Current value |
| --- | --- |
| `pis.runtime.admissions.active` | Admissions through initial handoff, excluding later waits for results and cleanup |
| `pis.runtime.runs.undrained` | Runs with incomplete futures |
| `pis.runtime.runs.exit.unconfirmed` | Runs with at least one pending direct execution exit |

These gauges sample independent live values. If two losing tasks in a race still run at
return, the last gauge counts one run while `pis.execution.exit.unconfirmed` adds two
to its cumulative total. When both exit, the gauge drops and the counter stays unchanged.
See the [outcome counters](../integrations/README.en.md#count-returned-results-with-micrometer)
and the [Prometheus example](../e2e/README.en.md).

Run `mvn -f integrations/pom.xml clean test` and `mvn -f e2e/pom.xml clean test`
to verify the local adapter against both registries.
The metrics CI job runs `ParRuntimeMetricsTest` and `QuoteServiceTest` before the HTTP
tests to cover concurrent binding, registry filters, composite registries and Spring wiring.
