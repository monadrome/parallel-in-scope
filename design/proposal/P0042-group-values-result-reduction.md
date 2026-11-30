# Group values result reduction

## Abstract

- Core motivation: `TaskGroupResult` offers two whole-group value reads,
  `valuesResult()` (an `ImmediateResult<GroupValues>`) and `valuesOrThrow()` (the documented
  main path, which throws the selected failure). Readers must compare their semantic difference
  (`ImmediateResult` wrapping versus a direct throw) before choosing. Removing `valuesResult()`
  would leave one value path; the non-throwing failure inspection stays available through
  `termination()`, `results()`, and `resultOf(...)`.
- Method items carried from the API surface reduction review (`proposal:P0002`): a reduction
  MUST first prove that downstream capability still has an equivalent replacement and give the
  failure mode removed and the migration path; it MUST NOT infer "nobody uses this externally"
  from in-repo call counts, and MUST NOT apply in-package live-surface analysis to the public
  product.
- Counterpoint that keeps this a weak, optional candidate: `valuesResult()` is a data branch
  that keeps the stored cause and adapts to Guava through `ImmediateResult.asFuture()`; the
  throwing entries do not offer either without a try/catch. Deciding this item requires weighing
  that capability against the single-path benefit.
- Rejected directions with reasons: deciding the removal from "zero internal calls" is rejected,
  because in-repo call counts say nothing about downstream use. Touching `TaskGroupResult`'s
  other accessors is out of scope: their retention reasons are in the decision-log entry "API
  surface reduction: retained after evaluation", and this item is independently severable.

## Candidate

**Before:**

```java
ImmediateResult<GroupValues> values = result.valuesResult();
```

**After:**

```java
if (result.termination().successful()) {
    GroupValues values = result.valuesOrThrow();
}
```

or read members one by one through `results()` / `resultOf(TaskKey)`.

**Failure mode removed:** two whole-group value paths coexisting, each with a different failure
transport, so readers compare them before choosing.

**Migration path:** callers that need the non-throwing branch read `termination()` first and
then `valuesOrThrow()`; callers that need the stored cause read `failedTaskResult()`; callers
that adapt to Guava wrap `valuesOrThrow()` in their own immediate future.
