# PIT audit: drop dead cancellation states (2026-12-04)

## Applicability and scope

A behaviour-preserving production refactor of two cancellation mechanisms, so PIT applies:

- `CancellationToken#commitAncestorCancellation` returns `true` after its transition attempt
  instead of re-reading `state() == PROPAGATED_CANCELLED`.
- `CancellationHooks$WaitWindow#close` no longer writes `DONE` after waiting out `INTERRUPTING`.

Failure modes guarded: a deadline backstop that records `TIMEOUT` over an ancestor's decision, and
a window interrupt that escapes its adapter call.

- Target classes: `CancellationHooks*`, `CancellationToken`, `CancellationToken$*`, and the
  unchanged collaborator `Checkpoints*`, which owns the only `commitAncestorCancellation` caller
  and opens and closes every wait window.
- Target tests: `io.github.monadrome.parallelinscope.*` (the core suite), minus the `pitest`
  profile's `excludedTestClasses` `*LincheckTest`: Lincheck attaches its own instrumentation agent
  and cannot run under PIT. `CancellationTokenLincheckTest` therefore checked no mutant here; it
  passes in the unmutated suite.
- Mutators: `CONDITIONALS_BOUNDARY`, `NEGATE_CONDITIONALS`, `INCREMENTS`, `INVERT_NEGS`,
  `NULL_RETURNS`, `FALSE_RETURNS`, `TRUE_RETURNS`, `PRIMITIVE_RETURNS`, `EMPTY_RETURNS`,
  `VOID_METHOD_CALLS`. No other exclusions.
- Scope run at `9ca91f95`, focused run at `bbb22702`; production, tests, and configuration are
  identical at both (`9ca91f95` adds only this record). JDK 25.0.4.1, PIT 1.30.2, no history
  input. Commands: `2026-12-04-drop-dead-cancellation-states/run-meta/commands.sh`.
- The branch was then rebased onto `dev/v0.6.0` at `408cd6a1`, which adds only
  `adr/0014-logging-backend-boundary.md`; `9ca91f95` became `160c0f22`, and
  `git diff 9ca91f95 160c0f22 -- core pom.xml .mvn scripts/run-pit-core.sh` is empty.

## Results

| Run | XML | Mutants | Raw statuses |
| --- | --- | ---: | --- |
| scope | `reports/scope.xml` | 237 | 215 KILLED, 7 SURVIVED, 15 TIMED_OUT |
| focused timeouts (`CancellationHooks*`, three deterministic test classes) | `reports/focused.xml` | 18 | 14 KILLED, 1 SURVIVED, 3 TIMED_OUT |

Logs are in `logs/`; `SHA256SUMS` covers every archived file. The unmutated suite passes
(3471 tests at `191d64ef`; the later commits change only a Javadoc, a race-claim proof, and this
record).

## Dispositions

### On the modified line

- `CancellationToken#commitAncestorCancellation`, `FALSE_RETURNS`, "replaced boolean return with
  false" (`SURVIVED`): **equivalent**. The only caller, the deadline backstop in `Checkpoints`, then
  calls `timeoutCancel()`. That return is reached only after this token read `RUNNING` and the
  transition to `PROPAGATED_CANCELLED` was attempted, so the token is no longer `RUNNING` in every
  interleaving (this call won, or another transition committed first). `timeoutCancel()`'s
  transition then fails and does nothing, and the backstop returns `true` either way.

The removed `set(DONE)` has no mutation site left.

### On unchanged lines

Each entry except the `WaitWindow#close` spin-condition timeout matches, by class, method, mutator,
and description, a disposition in `2026-12-03-deadline-aware-checkpoints.md`, whose arguments do not
depend on the two edited lines. That timeout is dispositioned here from the source and the focused
run.

- `SURVIVED`, **equivalent**: `Checkpoints#awaitUntil` (`TRUE_RETURNS` on `return true`,
  `FALSE_RETURNS` on both `return false`; constant for the same constant); `Checkpoints$Wait#begin`
  (`CONDITIONALS_BOUNDARY` on `callerNanos <= 0`; `Deadlines.after(now, 0)` is `now`);
  `CancellationHooks$WaitWindow#close` (removed `Thread::yield`; the spin still ends because
  `fire()` publishes `INTERRUPTED` in a `finally` block).
- `SURVIVED`, **accepted residual limitation** (maintainer, 2026-12-03): `Checkpoints$Wait#ended`,
  `CONDITIONALS_BOUNDARY` on the caller-limit test.
- `TIMED_OUT`, **expected mutation-induced liveness failure** (raw statuses stay `TIMED_OUT`): the
  14 `Checkpoints` wait-loop mutants of the earlier record's liveness table, in `awaitUntil`, the
  timed `checkGet`, the `checkAwait`, `checkAwaitTermination`, `checkJoin`, and `checkPut` lambdas,
  `Wait#begin`, `Wait#ended`, and `Wait#nextNanos`; and `CancellationHooks$WaitWindow#close`,
  `NEGATE_CONDITIONALS` on the spin condition, which spins forever once `fire()` published
  `INTERRUPTED`. The last one, together with `WaitWindow#fire`'s negated CAS and removed
  `set(INTERRUPTED)` (both `KILLED` in the scope run), is `TIMED_OUT` in the focused run.

## Review

Independent reviewers Kimi k3.1-pro and GPT-5.6-sol (different families from the Claude
implementer) approved the refactor's equivalence argument. GPT-5.6-sol rejected the first version
of this record for omitting `Checkpoints*` and the Lincheck exclusion; the scope run above
replaces it.

## Status

`pass`. Every mutant is `KILLED`, a proven equivalent, the accepted residual limitation, or an
expected mutation-induced liveness failure.
