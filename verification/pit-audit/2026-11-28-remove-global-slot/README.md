# PIT evidence: remove the process-wide installation slot, 2026-11-28

This directory archives the mutation runs for the change that removes `ParRuntime.installGlobal`
and `ParRuntime.global()`. The dispositions and overall status are in the parent record
[`2026-11-28-remove-global-slot.md`](../2026-11-28-remove-global-slot.md). The raw XML statuses are
the source of truth; PIT's console headline counts `TIMED_OUT` and `RUN_ERROR` as killed.

## Contents

- `reports/`: `mutations.xml` from each run, renamed by label.
- `run-meta/`: per-run metadata (revision, working-tree status, JDK, Maven, scope, mutators,
  command, exit status).
- `logs/`: gzipped Maven console output for each run.
- `SHA256SUMS`: checksums of every other file in this directory.

Verify with `shasum -a 256 -c SHA256SUMS` from this directory.
