# Refactoring review: deadline-aware checkpoints and Checkpoints.onCancellation

- Base / behavior head: b53bd330 / 6f7b259b
- Plan: sharded, 6 detectors, lenses M, C, D, S, V, T; uncovered: C shards 2-6, D/S/V shards 2-3,
  T shards 2-3 (the plan's 6-agent cap; listed in `plan.json` `uncovered`). The uncovered files are
  the main mechanism (`Checkpoints.java`, `CancellationHooks.java`) for some lenses and the new
  tests for T. Code review covers them; splitting the change was not practical because the
  adapters and the hooks share one registration mechanism.
- Rules read from: base
- Implementer model: claude-opus-5.5 (Claude)
- Evaluation: `gray-evaluation` complexity evidence is advisory and does not change pass/fail gates.

## Detectors

| Agent | Lenses | Reviewer | Model (served) | Family differs | Status | Findings |
|---|---|---|---|---|---|---|
| M | M | codex | kimi-code-cn/k3.1-pro (k3.1-pro) | yes | completed | 2 |
| C-1 | C | codex | zcode/GLM-5.4 (GLM-5.4) | yes | completed | see merged |
| D-1 | D | codex | kimi-code-cn/k3.1-pro (k3.1-pro) | yes | completed | see merged |
| S-1 | S | codex | zcode/GLM-5.4 (GLM-5.4) | yes | completed | 2 |
| V-1 | V | codex | kimi-code-cn/k3.1-pro (k3.1-pro) | yes | completed | 2 |
| T-1 | T | codex | zcode/GLM-5.4 (GLM-5.4) | yes | completed | 2 |

Served models confirmed in `magpie usage --csv` (all status 200). Merge: 8 findings (T0 4, T1 4),
0 incomplete, 0 not pinned; one conflict (R3 vs R6 on `Checkpoints#awaitUntil`).

## Dispositions

| Merged id | Rule | Symbol | Tier (detector -> final) | Disposition | Reason |
|---|---|---|---|---|---|
| R1 | M05 | `Checkpoints.Wait#nextNanos` | T1 -> T1 | applied (8918f4f2) | `CancellationToken.remaining()` already owns "remaining on the token's own clock, sentinel preserved"; `Duration.ofNanos(MAX).toNanos()` keeps `Long.MAX_VALUE`. Guarded by `CheckpointsDeadlineTest` (both clocks), `CheckpointsRemainingTest` |
| R2 | M06 | `CancellationHooks#token` | T0 -> T0 | applied (8918f4f2) | No caller |
| R3 | S03 | `Checkpoints#awaitUntil` | T1 -> rejected | rejected | Conflict with R6; R9 prefers not adding a generic template. A value-returning template would need a second functional interface carrying `ExecutionException` and `TimeoutException`, more surface than the three loops it removes; the loops differ in their "wait ended" signal (`false`, `null`, `TimeoutException`) and in `checkGet`'s timed rethrow. Recorded for a later pass if more adapters appear |
| R4 | S01 | `Checkpoints.Wait#interruptedByDeadline` | T0 -> T0 | applied (8918f4f2) | Renamed to `absorbDeadlineInterrupt`; Javadoc now names the flag restore and the `TIMEOUT` commit |
| R5 | V04 | `Checkpoints` class Javadoc | T0 -> rejected | rejected | The class Javadoc is the public contract users read (conventions: "Public Javadoc must make sense without reading package-private types"); the deadline table, acknowledgement, and log levels are user-visible guarantees, not maintainer-only mechanics. The design contract cross-references them; it is not a duplicate implementation note |
| R6 | V05 | `Checkpoints#awaitUntil` | T0 -> T0 | applied (8918f4f2) | Added `@param interruptedMessage`, the timed-deadline `false` result with flag restored, and the `@throws` paths |
| R7 | T03 | `CancellationHooksTest#anAbortRegisteredAfterTheDeadlinePassed…` | T1 -> T1 | applied as `test:` (6452fcaf) | Deterministic with `ManualClock.advanceWithoutFiring`; assertions unchanged. Moved out of the refactor commit because `verify` flags edits to test inputs as oracle edits, which R8 permits only for renames |
| R8 | T04 | `CancellationHooksTest#runInTask` | T1 -> deferred | deferred | Shared test helper across four classes (two pre-existing). Out of this change's purpose and touches pre-existing tests; open item for a test-helper consolidation pass |

## Verification

| Check | Status | Reason |
|---|---|---|
| spotless | pass | `mvn spotless:apply` before each commit; `spotless:check` in preflight |
| targeted tests | pass | Checkpoints*, CancellationHooksTest, LateFailureLoggingTest, ParMapAndCombineTest, AggregateReadRuleTest: 110 tests |
| full `mvn test` | pass | `mvn clean install` at 6f7b259b: 3447 tests; refactor and test commits rerun in the final full suite |
| `check-race-claims.py` | pass | 34 claims: 28 proven by mutation, 5 by reasoning, 1 by test; includes the new window claims |
| `refactoring-review.py verify --head 8918f4f2` | pass | growth 0.011, no oracle edits, no non-refactor commits |
| PIT | see delivery report | Production code changed; scope and results recorded with the delivery |

## Proposed checks

None mechanizable from this run.

## Handoff to code review

- Review range: b53bd330..HEAD; refactor commit: 8918f4f2
- Attack surface: behavior preservation of 8918f4f2 (R1's sentinel and clock, R4's unchanged
  semantics), and 6452fcaf (same assertions, deterministic input)
- Settled findings code review should not re-raise: R1-R8
