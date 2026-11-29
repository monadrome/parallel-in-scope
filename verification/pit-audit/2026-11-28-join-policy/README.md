# PIT evidence: scope-termination determinism and JoinPolicy.AWAIT_ALL, 2026-11-28

This directory archives the mutation runs for the join-policy change. The dispositions and
overall status are in the parent record [`2026-11-28-join-policy.md`](../2026-11-28-join-policy.md).
The raw XML statuses are the source of truth; PIT's console headline folds `TIMED_OUT` into its
killed count.

## Contents

- `reports/final.xml`, `reports/head-9bbeee48.xml`, `reports/focused-timeouts.xml`: `mutations.xml`
  of each run, named by label.
- `run-meta/`: revision, command (scope, mutators), JDK, and retry notes per run.
- `logs/final.log.gz`, `logs/head-9bbeee48.log.gz`, `logs/focused-timeouts.log.gz`: gzipped Maven
  console output per run.
- `logs/manual-prepareMember-adopted-null.log.gz`: a manual application of the
  `prepareMember` null-return mutant, killed by an alarm after `TaskGroupAdoptedFutureTest` hung.
- `logs/final-attempt1-coverage-flake.log.gz`: the first attempt, which PIT aborted in its
  coverage phase because `ParRuntimeQuiescenceTest#awaitQuiescenceAfterCloseWaitsOutStillRunningExecutions`
  did not pass without mutation; it produced no XML.
- `SHA256SUMS`: checksums of every other file in this directory.

Verify with `shasum -a 256 -c SHA256SUMS` from this directory.
