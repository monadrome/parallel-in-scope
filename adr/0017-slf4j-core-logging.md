# ADR 0017: Core logging goes through slf4j-api with no bundled provider

- Status: Accepted
- Date: 2026-12-05
- Decision scope: the core library's logging API, logging backend dependencies, and the
  application-side integration boundary
- Stability: beta
- Category: non-core
- Supersedes: [ADR 0014](0014-logging-backend-boundary.md)

## Context

[ADR 0014](0014-logging-backend-boundary.md) kept the core library on `java.util.logging` (JUL)
and named the successor to evaluate first: depending only on `slf4j-api`, with no concrete
provider. Its 2026-12-04 note listed what such a successor must weigh: adding `slf4j-api` is hard
to undo, the SLF4J 1.7/2.x binding split, the silent no-provider default, and the fact that JUL's
cost is not a reason to switch.

On 2026-12-05 the maintainer decided to replace JUL with SLF4J. SLF4J is the logging API that
applications embedding a Java library expect. With SLF4J, the library's records follow the
application's Logback or Log4j2 configuration directly. With JUL, each plain application has to
install a bridge and keep JUL's levels in step with its backend, or it loses the library's debug
records. The maintainer accepted the one new compile-scope transitive dependency and the
irreversibility the 2026-12-04 note describes. Performance is not part of the motivation: every
core log call is on a failure or risk path.

## Decision

The core library logs through `org.slf4j:slf4j-api` and carries no concrete provider. The build
compiles against the 2.0.x line, but the library calls only the classic API (`LoggerFactory`,
`Logger` level methods with message, arguments, and throwable), which the 1.7 and 2.x lines both
provide; it uses no fluent API, `Marker`, or `MDC`. The `slf4j-api` version that the application
resolves therefore decides how SLF4J finds its provider.

The library does not install, initialize, or reconfigure the application's logging backend. The
demo, integrations samples, and the verification consumer are applications, so they bind
`slf4j-simple`.

Each class logs through `LoggerFactory.getLogger(Owner.class)`, so logger names stay the fully
qualified class names that ADR 0014 made routable. The former JUL levels map to SLF4J levels:
`SEVERE` → `error`, `WARNING` → `warn`, `FINE` → `debug`. Each call site keeps its level.
A log call made directly on the thread that catches a failure formats its values with SLF4J `{}`
placeholders. A runtime diagnostic delivered through the announcements executor passes one
assembled string, built before the hand-off or inside the delivered task. A call site whose
arguments are costly to build guards the call with the level check.

The logging behaviors of ADR 0014 remain in force, restated against SLF4J:

1. Admission threads must not directly call the logging backend for runtime diagnostics: the
   registration, executor-wait, and enqueue-refusal warnings go through the runtime-owned
   announcements executor. Failure-path records (a failing listener or hook, a late failure, an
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

Rejected for the reasons in ADR 0014's 2026-12-05 note: the backend would depend on the classpath,
so an application logs differently when an unrelated dependency brings `slf4j-api` in; a present
API with no provider selects the NOP logger, which the library would have to detect; and every
capture test would need two modes.

### Option C: an own logger facade, or `System.Logger`

An own facade is rejected for the reason ADR 0014 gave: provider discovery, priority, class
loaders, and failure semantics exceed this project's needs. `System.Logger` requires Java 9, and
the published bytecode targets Java 8.

### Option D: depend on a concrete provider or bundle a bridge

Rejected for the reason ADR 0014 gave for concrete providers: a foundational library does not
choose the embedding application's backend. Bundling `slf4j-jdk14` would make that choice too,
and it would send every SLF4J record in the application to JUL.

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
blocking backend delays the thread that logs; for an executor handoff `Error` that thread is the
thread performing the handoff (the caller for the initial window, the thread that completed the
preceding element for a refill), and the affected element is settled only after the log call returns. The library must not rely on any provider being present, must not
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
