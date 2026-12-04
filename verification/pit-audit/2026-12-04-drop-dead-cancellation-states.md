# PIT audit: drop dead cancellation states (2026-12-04)

## Applicability and scope

A behaviour-preserving production refactor of two cancellation mechanisms, so PIT applies:

- `CancellationToken#commitAncestorCancellation` returns `true` after its transition attempt
  instead of re-reading `state() == PROPAGATED_CANCELLED`.
- `CancellationHooks$WaitWindow#close` no longer writes `DONE` after waiting out `INTERRUPTING`.

Failure modes guarded: a deadline backstop that records `TIMEOUT` over an ancestor's decision, and
a window interrupt that escapes its adapter call.

- Target classes: `CancellationHooks*`, `CancellationToken`, `CancellationToken$*`.
- Target tests: `io.github.monadrome.parallelinscope.*` (the whole core suite).
- Mutators: `CONDITIONALS_BOUNDARY`, `NEGATE_CONDITIONALS`, `INCREMENTS`, `INVERT_NEGS`,
  `NULL_RETURNS`, `FALSE_RETURNS`, `TRUE_RETURNS`, `PRIMITIVE_RETURNS`, `EMPTY_RETURNS`,
  `VOID_METHOD_CALLS`. No exclusions.
- Revision `bbb22702` (production, tests, and configuration), JDK 25.0.4.1, PIT 1.30.2, no
  history input. Commands: `2026-12-04-drop-dead-cancellation-states/run-meta/commands.sh`.

## Results

| Run | XML | Mutants | Raw statuses |
| --- | --- | ---: | --- |
| scope | `reports/scope.xml` | 95 | 90 KILLED, 2 SURVIVED, 3 TIMED_OUT |
| focused timeouts | `reports/focused.xml` | 18 | 14 KILLED, 1 SURVIVED, 3 TIMED_OUT |

Logs are in `logs/`; `SHA256SUMS` covers every archived file. The unmutated suite passes
(3471 tests at `191d64ef`; the later commit changes only a Javadoc and a race-claim proof).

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

- `CancellationHooks$WaitWindow#close`, `VOID_METHOD_CALLS`, "removed call to
  java/lang/Thread::yield" (`SURVIVED`): **equivalent**, as in the 2026-12-03 record. The spin still
  ends because `fire()` publishes `INTERRUPTED` in a `finally` block; only scheduling changes.
- `TIMED_OUT` in both runs, each **expected mutation-induced liveness failure**; raw statuses stay
  `TIMED_OUT`:
  - `CancellationHooks$WaitWindow#fire`, `NEGATE_CONDITIONALS` on the `WAITING → INTERRUPTING`
    CAS: the winning call returns at once and leaves the window `INTERRUPTING`, so `close()` spins
    forever.
  - `CancellationHooks$WaitWindow#fire`, `VOID_METHOD_CALLS`, "removed call to
    java/util/concurrent/atomic/AtomicInteger::set" (`INTERRUPTED`): the window stays
    `INTERRUPTING`, so `close()` spins forever.
  - `CancellationHooks$WaitWindow#close`, `NEGATE_CONDITIONALS` on the spin condition: the loop
    spins while the state is not `INTERRUPTING`, which is forever once `fire()` published
    `INTERRUPTED`.

## Review

Independent reviewers Kimi k3.1-pro and GPT-5.6-sol (different families from the Claude
implementer) approved the refactor's equivalence argument before this run.

## Status

`pass`. Every mutant is `KILLED`, a proven equivalent, or an expected mutation-induced liveness
failure reproduced in the focused run.
