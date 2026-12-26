# AGENTS.md - parallel-in-scope-integrations

## Project

Standalone Java 8 sample project showing `parallel-in-scope` together with
Resilience4j, Sentinel, and Spring. It consumes the published library artifact,
like `demo/`, but stays a separate project so its third-party dependencies never
reach the demo or the library. The current development line is `dev/v0.7.0`;
the module and its default library dependency track `0.7.0-SNAPSHOT`.

| Package | Content |
|---|---|
| `integrations.support` | `Cancellations`: tells downstream failures from cancellation |
| `integrations.resilience4j` | `ResilientCall`: Retry and CircuitBreaker inside a body |
| `integrations.sentinel` | `SentinelGuard`, `SentinelFlowRules`: Sentinel entries inside a body |
| `integrations.spring` | `ParallelInScopeConfiguration`, `ParRuntimeLifecycle`: wiring and shutdown |
| `integrations.app` | `QuoteService`, `QuoteApplication`: one service combining all three |

## Commands

Install the library first from the repository root with JDK 25:
`mvn install -DskipTests -Dmaven.javadoc.skip=true`. Install the local recorder with
`mvn -f micrometer/pom.xml clean install`. Then run from `integrations/`:

```bash
mvn test                        # all tests
mvn test -Dtest=<TestClass>     # targeted test
mvn spotless:apply              # format Java sources
mvn spotless:check              # verify formatting
mvn exec:java                   # run integrations.app.QuoteApplication
mvn dependency:tree             # dependency audit
```

Java 8 runtime check: the repository's `.mvn/jvm.config` holds JDK 9+ flags,
so point Maven at this directory when running on JDK 8:

```bash
MAVEN_BASEDIR="$PWD" JAVA_HOME=<jdk8-home> mvn test
```

Keep the sample outside the default Maven reactor.

## Critical Rules

- Depend on the published library artifact; never reference the root project's
  source tree. Use only public API from `io.github.monadrome.parallelinscope`
  and `io.github.monadrome.queues`. Do not declare integration classes in either
  library package or use package-private core types.
- Keep integration dependencies on their newest Java 8 release lines:
  Resilience4j 1.7.x, Sentinel 1.8.x, Spring Framework 5.3.x. Resilience4j 2.x
  and Spring 6.x need Java 17. Moving to them changes this module's Java
  baseline; that change and any added dependency go through a PR flagged under
  `Needs maintainer`.
- The dependency audit reads this POM. Check Java 8 compatibility when upgrading.
- Acquire and release resilience and flow-control permits around each downstream
  call inside the task body, even when that task runs inline on the caller.
  Keep the enclosing `runAll()` or `raceK(k)` outside the permit.
- Never count cancellation as a downstream failure: route breaker, retry, and
  Sentinel error recording through `Cancellations.causedByCancellation`.
- Never swallow `InterruptedException`. Resilience4j 1.7 rethrows an interrupted
  retry backoff as an undeclared `InterruptedException` with the flag cleared;
  `ResilientCall` restores the flag. Keep that translation when touching it.
- Register physical `ThreadPoolExecutor` pools, not Spring's
  `ThreadPoolTaskExecutor`; close the runtime and await quiescence in the
  lifecycle stop phase, before executor beans are destroyed.
- Sentinel rules and statistics are JVM-global. Tests use a distinct resource
  name each and clear rules after each test. Do not assert on Sentinel's
  thread-grade limit with concurrent first entries: its check-then-increment
  can admit more than the limit. Hold the permits first, then assert.
- The repository-wide comment, spelling, accessor, and commit conventions in
  the root `AGENTS.md` apply here.

## Done Criteria

- For documentation alone, follow [local verification](../contributing/delivery.md#local-verification).
- For executable sample or build changes, run `mvn spotless:check` and `mvn test`
  on JDK 25 and `mvn test` on JDK 8 with `MAVEN_BASEDIR` set as above.
- A new safeguard gets a test, reverse-verified by disabling the safeguard and
  watching the test fail.
- Update `README.md` and `README.en.md` when samples or their behavior change.
