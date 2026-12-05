- Collection accessors whose contents are never null now declare Guava immutable types, so the
  signature states that they cannot change. They return the same snapshots
  as before; no contents, ordering, or equality change:
  `ParRuntime.pars()`, `TaskGroup.members()`, `TaskBatch.results()`, `TaskBatchResult.results()`,
  `TaskBatchResult.unexitedExecutions()`, `TaskBatchResult.terminationKindCounts()`,
  `BatchRaceResult.results()`, `BatchRaceResult.unexitedExecutions()`,
  `BatchRaceResult.winnerIndices()`, `BatchCombinedResult.unexitedExecutions()`,
  `TaskGroupResult.results()`, `TaskGroupResult.members()`, `TaskGroupResult.unexitedExecutions()`,
  and `TaskGroupResult.terminationKindCounts()` return `ImmutableList` or `ImmutableMap`;
  `ExecutorWaitReport.cyclicComponents()` returns `ImmutableList<Component>`, and
  `Component.members()` and `Component.cycle()` return `ImmutableList<ImmutableSet<ParId>>`.
  Accessors whose elements may be null keep `List`: `TaskBatchResult.completions()`,
  `BatchRaceResult.completions()`, `TaskBatchResult.valuesOrThrow()`,
  `BatchRaceResult.winnerValuesOrThrow()`, and `TaskBatch.valuesOrThrow()`, because Guava
  immutable collections reject null. Migration: recompile against this release, since the
  return-type change breaks binary compatibility. Assigning a result to `List`, `Map`, or a
  wider type still compiles. Code that names the element type of `Component.members()` or
  `Component.cycle()` as `Set<ParId>` inside a generic type, such as `List<Set<ParId>>` or an
  AssertJ `containsExactly(Collections.singleton(id))`, uses `ImmutableSet<ParId>`
  (`ImmutableSet.of(id)`) instead. Error Prone's `DoNotCall` check now flags mutation calls
  such as `result.results().add(...)` at compile time; they always threw
  `UnsupportedOperationException`.

