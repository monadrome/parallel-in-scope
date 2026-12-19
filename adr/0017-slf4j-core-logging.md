# ADR 0017: Core logging goes through slf4j-api with no bundled provider

- Status: Accepted
- Date: 2026-12-05
- Decision scope: the core library's logging API, logging backend dependencies, and the
  application-side integration boundary
- Stability: beta
- Category: non-core
- Supersedes: ADR 0014, Core logging stays on JUL, backend integration is the application's
  responsibility (2026-11-08, [retired](../design/decision-log.md#jul-logging))
- Partially superseded by: [executor dependencies](../design/task-graph.md) and [ADR 0018](0018-executor-owned-queue-admission.md) (warning examples and the dependency recorder category)

## Context

On 2026-12-05 the maintainer chose `slf4j-api`, the provider-free option ADR 0014 recommended
evaluating first. A plain application using Logback or Log4j2 can then route library logs
directly. With `java.util.logging` (JUL) it had to install a bridge and synchronize log levels
or lose debug records. The maintainer accepted the cost of a transitive dependency that would
be hard to remove. Performance played no part since core logs only failures and risks.

## Decision

The core library logs through `org.slf4j:slf4j-api` and carries no concrete provider. The build
compiles against the 2.0.x line, but the library calls only the classic API (`LoggerFactory`,
`Logger` level methods with message, arguments, and throwable), which the 1.7 and 2.x lines both
provide; it uses no fluent API, `Marker`, or `MDC`. The `slf4j-api` version that the application
resolves therefore decides how SLF4J finds its provider.

The library does not install, initialize, or reconfigure the application's logging backend. The
demo, integrations samples, and the verification consumer are applications, so they bind
`slf4j-simple`.

Classes normally use `LoggerFactory.getLogger(Owner.class)` to preserve the fully qualified
names that ADR 0014 made routable. The [dependency recorder](../design/task-graph.md)
keeps its original category explicitly across its class rename.
The former JUL levels map to SLF4J levels:
`SEVERE` → `error`, `WARNING` → `warn`, `FINE` → `debug`. Each call site keeps its level.
A log call made directly on the thread that catches a failure formats its values with SLF4J `{}`
placeholders. A runtime diagnostic delivered through the announcements executor passes one
assembled string, built before the hand-off or inside the delivered task. A call site whose
arguments are costly to build guards the call with the level check.

The logging behaviors of ADR 0014 remain in force, restated against SLF4J:

1. Admission threads must not directly call the logging backend for runtime diagnostics: the
   TTL registration warning and dependency recording errors use the runtime-owned
   announcements executor. See [executor dependencies](../design/task-graph.md) and
   [queue admission](0018-executor-owned-queue-admission.md) for retired warnings.
   Failure-path records (a failing listener or hook, a late failure, an
   executor handoff `Error`) are logged on the thread that catches the failure.
2. A logging delivery or backend failure must not change task, cancellation, or cleanup results.
3. Logging is best effort; diagnostic information that must be read reliably must be provided
   through report or observation APIs.
4. Log categories use stable logger names per class or mechanism, so users can route or mute
   records through their backend's configuration.

Core tests put `org.slf4j:slf4j-jdk14` on the test classpath only. It routes SLF4J back to JUL, so
tests keep capturing records with a JUL `Handler` on the owning class's logger and assert the
mapped JUL levels. The published artifact declares no provider.

## Alternatives Considered

### Option A: keep JUL (ADR 0014)

No transitive logging dependency, and `WARNING` records reach stderr with no setup. Rejected by
the maintainer: plain applications on Logback or Log4j2 must install and tune a bridge, and the
library's records stay outside the logging API the ecosystem uses.

### Option B: optional `slf4j-api`, used when present, with JUL as the fallback

An unrelated dependency could change the backend. Detecting the NOP logger to preserve JUL
warnings would complicate fallback and require two modes for every log capture test.

### Option C: a custom logger facade or `System.Logger`

A custom facade adds provider discovery, priority, class loader, switching, and failure handling
beyond the project's needs. `System.Logger` requires Java 9 and the published bytecode targets Java 8.

### Option D: depend on a concrete provider or bundle a bridge

Applications choose their backend. Bundling `slf4j-jdk14` would route every SLF4J record in the
application to JUL.

### Option E: a project-owned test provider that records SLF4J events

A test-scope `SLF4JServiceProvider` could record SLF4J levels and events directly, without JUL.
Rejected: it reimplements a provider and its formatting in test code and requires rewriting every
capture test, while `slf4j-jdk14` keeps the existing capture and failure-injection tests
unchanged. The cost is that tests assert JUL levels through the fixed `slf4j-jdk14` mapping.

## Consequences

Positive: applications route the library's records with the configuration they already use for
everything else, with no bridge or JUL level tuning; records carry the SLF4J level vocabulary;
the four delivery and isolation rules carry over unchanged.

Costs: `slf4j-api` becomes a compile-scope transitive dependency of every core consumer, and
removing it later would break consumers that rely on it without declaring it. With no provider on
the classpath, SLF4J selects the NOP logger and the library's warnings are no longer printed to
stderr; the changelog names this migration action. An application whose resolved `slf4j-api`
version does not match its provider, for example `slf4j-api` 2.x with a Logback 1.2 binding, also
gets the NOP logger; aligning the two is the application's task.

Risks and boundaries: provider selection, version alignment, and duplicate providers are the
application's responsibility. Each class looks up its logger once, in its static initializer, as
it did with JUL. If the provider fails to initialize, SLF4J fails every lookup, so the library's
classes fail to initialize too, like every other SLF4J-based library in the application. The
library does not guard the lookup with a fallback logger: that would make its logging depend on
class-initialization order, the cost that rejected Option B. A failure-path record is logged
synchronously inside its `catch (Throwable)`, so a throwing backend cannot change a result, but a
blocking backend delays the thread that logs. An executor handoff `Error` is logged only after the
affected elements are settled, so that delay never holds a result pending. The library must not rely on any provider being present, must not
treat an unavailable or failing backend as a task failure, and must keep test providers out of the
published artifact.

## Reconsideration

Reopen this decision with a successor ADR only when one of the following occurs:

- the `slf4j-api` transitive dependency becomes a deployment blocker for a supported embedding
  scenario;
- the published baseline moves past Java 8 and `System.Logger` becomes the facade foundational
  libraries are expected to use;
- a new public diagnostic contract needs structured-event capabilities that neither SLF4J nor the
  report APIs can express.

Reopening must re-evaluate the no-provider default, the 1.7/2.x split, Java 8 compatibility,
class-loader boundaries, and the delivery-isolation rules above.

## History

On 2026-12-12 the references to the retired ADR 0014 and its December notes were condensed.
The decision and alternatives are unchanged.

On 2026-12-18 the executor graph stopped issuing the cycle warnings previously listed here.

On 2026-12-19 the [dependency recorder](../design/task-graph.md) retained its original
logger name when its class changed. Previously every category followed the current owner class.
