---
name: use-parallel-in-scope
description: Use the Java parallel-in-scope library in a consumer application. Select, implement, review or debug bounded batches, racing replies, task groups, deadlines, cancellation and executor or context integration when the user requests this library or their module already depends on it.
---

# Use Parallel in Scope

Work in the consumer's application. Follow the user's language and task. For an explanation or review, explain or review without editing. For an implementation, preserve the caller's observable behavior unless the user asks to change it. Don't convert unrelated parallel code or add a dependency just because the task mentions concurrency.

## Resolve the version before selecting APIs

Find the module that owns the call. Inspect its resolved `io.github.monadrome:parallel-in-scope` dependency, including inherited versions, overrides and lockfiles. Prefer the project's own wrapper and build configuration. For example, in the target module use Maven `dependency:tree -Dincludes=io.github.monadrome:parallel-in-scope` or Gradle `dependencyInsight --dependency parallel-in-scope --configuration compileClasspath` when available. Check the actual compile classpath if the build is customized.

Use the matching sources, Javadoc or `javap -classpath <jar> io.github.monadrome.parallelinscope.<Type>`. When there is no dependency and the user asks to adopt the library, follow their version and build constraints. If unresolved, state the assumption before giving version-specific code. Never upgrade just to make an example compile.

**Version check.** The original throwable of an unsuccessful `ImmediateResult` is exposed by `failure()` on 0.6.0 and `throwable()` in the 0.7.0 development line. Check the receiver type. `ScopeTermination.failure()` is a separate API. Snapshots can change under the same version string.

In 0.6.0, `Par.map`, `Par.mapAndCombine` and `Par.raceK` execute immediately. On the 0.7.0 development line, `Par.batch(...).map(...)` only declares work. Choose `runAll()`, `combine(...).runAll()` or `raceK(k)` to execute it.

## Route by the outcome the caller needs

Read the relevant row and linked section first. Follow another route only if it affects the task. The bundled notes work offline.

| Caller needs | Open | Decision to preserve |
|---|---|---|
| First call, dependency setup or existing pools | [Setup](references/patterns.md#setup) | Who owns the runtime and executors? |
| Same operation for each input, limited fan-out | [Batch](references/patterns.md#batch) | Input order, maximum outstanding work and failure policy |
| Partial results, failed items or a null value | [Outcomes](references/patterns.md#outcomes) | Does a failed item stop siblings? |
| First successful replica or any k replies | [Race](references/patterns.md#race) | Are replies interchangeable and safe to abandon? |
| Named, different operations or a dependent combine | [Group](references/patterns.md#group) | Which inputs must succeed before combining? |
| Pass typed request inputs to tasks or a combine | [Scope inputs](references/patterns.md#scope-inputs) | Which keys should follow the active request, and which values should be saved now? |
| In-flight Guava calls, shared cache, future adapters | [Ownership](references/pitfalls.md#ownership) | Who can cancel a shared producer? |
| Timeout, interruption, nested work or shutdown | [Lifetime](references/pitfalls.md#lifetime) | When is it safe to release resources? |
| Stalled pool, queue pressure or slow calls | [Diagnosis](references/pitfalls.md#diagnosis) | Is work waiting for admission, execution or cleanup? |
| MDC, tracing, Spring, retry or traffic limiting | [Integrations](references/pitfalls.md#integrations) | Which thread runs the call and restores context? |
| Write tests, investigate a flaky test or assess reliability | [Evidence](references/testing.md) | Which observable property would falsify the claim? |

## Read the matching public docs

Use the dependency's matching checkout if available. Otherwise, for a released version, resolve the paths in the notes against
`https://github.com/monadrome/parallel-in-scope/blob/v<VERSION>/`.
For example, [0.6.0 guide](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/en/user-guide.md).
For 0.7.0-SNAPSHOT use the [development guide](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/docs/en/user-guide.md) as orientation and verify signatures locally. Its quickstart intentionally installs the stable release.
Use `docs/zh/` for Chinese readers. For an older tag without the linked page, use that version's API and tests. The library's contributor instructions do not govern a consumer application.

## Deliver the smallest useful change

Before editing, identify the current ordering, failure, timeout and ownership expectations from callers and tests. Ask only if a missing choice materially changes the result. In particular, switching from wait-all to fail-fast can cancel side effects that previously ran.

Compile against the resolved dependency and run the focused consumer tests for implementation work. Choose [checks that exercise the changed behavior](references/testing.md). Report the version, behavior changed, evidence obtained and any unverified assumption. Never present a cancellation request as proof that work stopped.
