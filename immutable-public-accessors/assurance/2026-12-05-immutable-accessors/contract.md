# Frozen contract: immutable collection return types (run 2026-12-05-immutable-accessors)

Scope: commits c5eb99fc (declared return types) and 083a9f22 (BatchRaceResult delegation) on
`dev/v0.6.0` base 75a4ac53. Evidence sources: `inputs/changelog-entry.md`,
`inputs/design-synchronous-scope-exit-public-results.md`, `inputs/design-task-group-requirements.md`,
`inputs/conventions-immutability.md`, and the Javadoc in `inputs/api/`.

Shared rule for every contract below: an accessor declared as a Guava immutable type returns an
instance of that type. Its contents never include null. Any mutation attempted through the
`java.util` interface (`add`, `clear`, `put`, `remove`) throws `UnsupportedOperationException`
and leaves the contents unchanged. Equality follows the `java.util.List` / `Map` / `Set` contracts,
so an accessor result equals a `java.util` collection with the same contents. These rules come
from the changelog entry; all other observable behavior is unchanged by this change.

## C-001 Batch result collections (`Par.map` -> `TaskBatchResult`)

- Precondition: a `Par` built from a `ParRuntime` with one registered executor; `map` over a list of
  `n` inputs with a timeout option; every element completes.
- `results()` MUST be an `ImmutableList` of size `n` in input order.
- `unexitedExecutions()` MUST be an `ImmutableMap`; it MUST be empty exactly when
  `executionExitConfirmed()` is true.
- `terminationKindCounts()` MUST be an `ImmutableMap`; the counts MUST sum to `n`, and its keys MUST
  iterate in `TaskTermination.Kind` declaration order.
- Uncertainty: whether repeated calls return the same instance is not documented.

## C-002 Accessors whose elements may be null keep `List`

- Precondition: a `Par.map` batch where one element's function returns `null` and the others return
  non-null values; all succeed.
- `TaskBatchResult.valuesOrThrow()` MUST return a `List` that contains `null` at that element's input
  index, without throwing `NullPointerException`; the list MUST be unmodifiable.
- `TaskBatchResult.completions()` MUST be a `List` of size `n` in input order whose entries MAY be
  null (null means exit or observation publication was not confirmed before return).
- Uncertainty: `TaskBatch.valuesOrThrow()` is declared `List<T>` without `@Nullable`; whether it may
  contain null is not stated (see contract gaps).

## C-003 Race result collections (`Par.raceK` -> `BatchRaceResult`)

- Precondition: `raceK(k, inputs, function, options)` with `k` less than the input count, where at
  least `k` elements succeed.
- `results()` MUST be an `ImmutableList` with one entry per input, in input order.
- `unexitedExecutions()` MUST be an `ImmutableMap`; empty exactly when `executionExitConfirmed()`.
- `winnerIndices()` MUST be an `ImmutableList` of exactly `k` distinct input positions on success,
  each naming an element whose `results()` entry succeeded.
- `winnerValuesOrThrow()` MUST return `k` values aligned with `winnerIndices()`; values MAY be null.
- When the race fails with an unchecked exception, `winnerValuesOrThrow()` MUST throw that exception
  as-is; when it fails with a checked exception, it MUST throw `CompletionException` wrapping it.
- Uncertainty: the exact exception message text is not part of the documented contract.

## C-004 Group result maps (`runAll` -> `TaskGroupResult`)

- Precondition: a task group with named members declared in a known order, optionally with a
  combine; `runAll` completes.
- `results()` MUST be an `ImmutableMap` with every member's name as a key, iterating in member
  declaration order; the combine is not a key.
- `members()` MUST be an `ImmutableMap`; its keys are the members whose final observation was confirmed
  before return (an absent entry was not confirmed), in declaration order.
- `unexitedExecutions()` MUST be an `ImmutableMap`, empty exactly when `executionExitConfirmed()`.
- `terminationKindCounts()` MUST be an `ImmutableMap` counting every member and the combine (when
  declared) exactly once, with keys in `TaskTermination.Kind` declaration order.

## C-005 Live group member map (`TaskGroup.members()`)

- Precondition: a started task group (asynchronous start) with named members.
- `members()` MUST be an `ImmutableMap` of each plain member's future keyed by name in declaration
  order; the terminal combine MUST NOT be a key.

## C-006 Runtime topology (`ParRuntime.pars()`)

- Precondition: a `ParRuntime` built with executors registered under known `ParId`s.
- `pars()` MUST be an `ImmutableMap` whose keys are exactly the registered ids and whose values are
  the entries returned by `par(id)` for the same ids.

## C-007 Executor wait report (`ParRuntime.executorWaitReport()`)

- Precondition A: a runtime with no nested admission. `cyclicComponents()` MUST be an empty
  `ImmutableList`.
- Precondition B: a task running on executor `io` performs a nested synchronous batch on the same
  executor `io` (a self-wait). `cyclicComponents()` MUST be an `ImmutableList` containing a component
  whose `members()` and `cycle()` are `ImmutableList<ImmutableSet<ParId>>`; for a single executor each
  holds one `ImmutableSet` equal to the set of ids that executor is registered under.

## C-008 Asynchronous batch futures (`TaskBatch.results()`)

- Precondition: an asynchronously started batch over `n` inputs.
- `results()` MUST be an `ImmutableList` of `n` futures in input order.

## C-009 Combined batch (`BatchCombinedResult.unexitedExecutions()`)

- Precondition: a batch with a combine step that completes.
- `unexitedExecutions()` MUST be an `ImmutableMap`, empty exactly when `executionExitConfirmed()`.
