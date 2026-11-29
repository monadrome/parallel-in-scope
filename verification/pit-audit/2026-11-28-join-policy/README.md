# PIT evidence: scope-termination determinism and JoinPolicy.AWAIT_ALL, 2026-11-28

This directory archives the final mutation run for the join-policy change. The dispositions and
overall status are in the parent record [`2026-11-28-join-policy.md`](../2026-11-28-join-policy.md).
The raw XML statuses are the source of truth; PIT's console headline folds `TIMED_OUT` into its
killed count.

## Contents

- `reports/final.xml`: `mutations.xml` of the final run.
- `run-meta/final.txt`: revision, command (scope, mutators), JDK, and the retry note.
- `logs/final.log.gz`: gzipped Maven console output of the final run.
- `logs/final-attempt1-coverage-flake.log.gz`: the first attempt, which PIT aborted in its
  coverage phase because `ParRuntimeQuiescenceTest#awaitQuiescenceAfterCloseWaitsOutStillRunningExecutions`
  did not pass without mutation; it produced no XML.
- `SHA256SUMS`: checksums of every other file in this directory.

Verify with `shasum -a 256 -c SHA256SUMS` from this directory.
