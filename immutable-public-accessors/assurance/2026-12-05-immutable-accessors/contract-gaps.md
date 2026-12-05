# Contract gaps (run 2026-12-05-immutable-accessors)

## Missing input boundaries and nullability

- G-1: `TaskBatch.valuesOrThrow()` is declared `List<T>` while a task may return null, and the
  synchronous `TaskBatchResult.valuesOrThrow()` is declared `List<@Nullable T>`. The asynchronous
  form does not state whether its list may contain null.
- G-2: Whether a narrowed accessor returns the same instance on repeated calls is undocumented. Callers
  should not depend on identity.

## Missing distinction between final results and live observation

- G-3: The iteration order of `unexitedExecutions()` maps is not documented for batches or groups.

## Missing exception types or validation order

- G-4: The message text of `BatchRaceResult.winnerValuesOrThrow()` failures is not part of the
  contract; only the exception type and cause are.
