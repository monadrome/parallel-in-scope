# Candidate plan

All executable candidates use only the public signatures under `api/`, create borrowed executors through
JUnit test helpers, and release every runtime and executor in `@AfterEach`. Unless noted otherwise, batch
operations use an explicit ten-second timeout. Shared collection assertions check the declared Guava type,
ordinary `List`/`Map`/`Set` equality, absence of null containers/keys/values, rejection of `add`/`put`,
`remove`, and `clear`, and unchanged contents after every rejected mutation. Repeated-accessor object
identity is deliberately not asserted.

## CONTRACT-TDD-001 — C-001

- **Precondition:** one registered executor and a three-element `Par.map` whose functions all succeed.
- **Operation:** map `[3, 1, 2]` to ten times each input, then read all result collections.
- **Observations:** per-element success/value and input order; `results()`, `unexitedExecutions()`,
  `terminationKindCounts()`, and `executionExitConfirmed()`.
- **Assertions:** `results()` is a three-entry `ImmutableList` in input order; unexited executions are an
  `ImmutableMap` and are empty exactly when exit is confirmed; counts are an `ImmutableMap`, total three,
  contain `SUCCESS:3`, and follow enum declaration order; all immutable accessors reject mutation.
- **Uncertainty:** no assertion about whether repeated accessors return the same instance.

## CONTRACT-TDD-002 — C-002

- **Precondition:** three successful batch elements where input `2` maps to null and the others map to
  non-null integers.
- **Operation:** call `valuesOrThrow()`, `completions()`, and the middle element's `valueOrThrow()`.
- **Observations:** null at input index one, list size and ordering, and available observations' indices.
- **Assertions:** values are `[10, null, 30]` without an NPE and the returned `List` rejects mutation;
  completions are a three-entry `List` in input order, accepting null entries while checking every present
  entry's `taskIndex()` and success; the middle `ImmediateResult` also reads as null.
- **Uncertainty:** observations may be absent (null), so the candidate does not require all three to exist;
  no broader claim is made about asynchronous `TaskBatch.valuesOrThrow()`.

## CONTRACT-TDD-003 — C-003

- **Precondition:** `raceK(2, [1, 2, 3], ...)` on one executor, with every candidate returning a successful
  null value, so at least two successes are available.
- **Operation:** read candidate results, unexited executions, winner indices, and winner values.
- **Observations:** one result per input, two accepted distinct positions, and value/position alignment.
- **Assertions:** results and winner indices are `ImmutableList`; unexited executions are an `ImmutableMap`
  empty exactly when exit is confirmed; there are three candidate entries and two distinct in-range winners;
  each winner points to a successful result; winner values are exactly two nulls aligned with those results.
- **Uncertainty:** the third candidate may succeed or be cancelled after quorum; the candidate does not
  constrain its outcome or winner acceptance order.

## CONTRACT-TDD-004 — C-003

- **Precondition:** two separate one-of-two races whose candidates all fail, one with an
  `IllegalStateException` and one with a checked `Exception`.
- **Operation:** invoke `winnerValuesOrThrow()` on each failed race.
- **Observations:** thrown exception type, identity, and cause.
- **Assertions:** the unchecked instance is rethrown as-is; the checked instance is wrapped in
  `CompletionException` with the original instance as its cause.
- **Uncertainty:** exception message text is not asserted.

## CONTRACT-TDD-005 — C-004

- **Precondition:** a group declaring `first`, `second`, and terminal combine `total` in that order; all
  three tasks complete successfully.
- **Operation:** run the group synchronously and inspect results, available member observations, exit data,
  counts, and the terminal result.
- **Observations:** exact result keys, observation ordering and names, count sum, and combine value.
- **Assertions:** result and member maps are `ImmutableMap`; result keys are exactly `[first, second]` in
  declaration order and exclude `total`; available member keys retain declaration order and match their
  observation names; unexited executions are empty exactly when exit is confirmed; counts include two
  members plus one combine (`SUCCESS:3`) in enum order; the combine returns five.
- **Uncertainty:** member observations may be omitted when publication was not confirmed, so membership in
  `members()` is not forced beyond the observations actually returned.

## CONTRACT-TDD-006 — C-006

- **Precondition:** a runtime with two different ids registered to two known executors.
- **Operation:** compare `pars()` with entries independently obtained using `par(id)`.
- **Observations:** key set, iteration order, values, runtime type, and mutation behavior.
- **Assertions:** `pars()` is an `ImmutableMap` with exactly the two registration keys in registration
  order; each value is the same `Par` instance returned by `par(id)`; the map equals a `LinkedHashMap` with
  the same entries and rejects mutation.
- **Uncertainty:** none beyond the shared repeated-accessor identity exclusion.

## CONTRACT-TDD-007 — C-007

- **Precondition A:** a runtime with one executor and no nested admission.
- **Operation:** read `executorWaitReport().cyclicComponents()`.
- **Observations:** empty content and immutable collection behavior.
- **Assertions:** components are an empty `ImmutableList`, equal to `Collections.emptyList()`, and reject
  mutation without changing contents.
- **Uncertainty:** this candidate does not infer anything about unregistered or externally invisible waits.

## CONTRACT-TDD-008 — C-007

- **Precondition B:** two ids, `io` and `io-alias`, share one two-thread executor. An outer synchronous
  batch task on `io` performs a nested synchronous batch on the same executor; two threads avoid an actual
  starvation deadlock.
- **Operation:** complete the nested and outer batches, then read the accumulated executor wait report.
- **Observations:** one self-wait component, its member executors, and one concrete cycle.
- **Assertions:** components, `members()`, and `cycle()` are `ImmutableList`; each nested executor-id
  collection is an `ImmutableSet`; the single member/cycle entry equals `{io, io-alias}`; all mutation
  attempts fail and leave contents unchanged.
- **Uncertainty:** no assertion is made about diagnostic log text or wall-clock timing.

## CONTRACT-TDD-009 — C-009

- **Precondition:** `mapAndCombine` over three successful elements with a successful terminal sum.
- **Operation:** read the terminal value, unexited execution map, and exit-confirmation flag.
- **Observations:** combine result and the exact relationship between exit confirmation and the map.
- **Assertions:** terminal value is nine; `unexitedExecutions()` is an `ImmutableMap` with no null entries,
  equals an ordinary map with the same contents, rejects mutation, and is empty exactly when exit is
  confirmed.
- **Uncertainty:** the candidate does not require a particular nonempty unexited-execution timing race.

## C-005 — blocked by sanitized public API

No candidate ID is assigned. `TaskGroup.members()` requires a `TaskGroup` returned by an asynchronous group
start, but neither `TaskGroup` nor an asynchronous group-start method exists under `api/`. Writing such a
test would require guessing inaccessible types/methods or reflection, contrary to the output rules.

- **Required precondition if the API is supplied:** asynchronously start a group with named plain members
  and a terminal combine.
- **Planned observations/assertions:** `members()` is an `ImmutableMap` of each plain member future keyed
  in declaration order, excludes the combine, rejects mutation, and contains no nulls.

## C-008 — blocked by sanitized public API

No candidate ID is assigned. `TaskBatch.results()` requires a `TaskBatch` returned by an asynchronous batch
start, but neither `TaskBatch` nor an asynchronous batch-start method exists under `api/`. The synchronous
`TaskBatchResult` is a different public type and cannot establish this contract.

- **Required precondition if the API is supplied:** asynchronously start a batch over `n` inputs.
- **Planned observations/assertions:** `results()` is an `ImmutableList` of exactly `n` non-null futures in
  input order, equal to an ordinary list with the same future entries, and unchanged after rejected
  mutations.
