# PIT evidence: deadline-aware checkpoints and `Checkpoints.onCancellation`, 2026-12-03

This directory archives the mutation runs for the deadline-aware checkpoints change. The
dispositions and overall status are in the parent record
[`2026-12-03-deadline-aware-checkpoints.md`](../2026-12-03-deadline-aware-checkpoints.md). The raw XML
statuses are the source of truth; PIT's console headline folds `TIMED_OUT` into its killed count.

## Contents

- `reports/p1-checkpoints.xml` through `reports/p6-group.xml`: `mutations.xml` of each full
  partition, named by label.
- `reports/focused-timeouts.xml`, `reports/focused-taskgroup.xml`: the focused reruns that
  attribute the full runs' timeouts.
- `logs/<label>.log.gz`: gzipped Maven console output per run.
- `run-meta/run.sh`: the six serial partition commands; `run-meta/focused-*.sh`: the focused
  commands; `run-meta/revision`: the source revision; `run-meta/toolchain`: JDK and Maven versions.
- `SHA256SUMS`: checksums of every other file in this directory.

Verify with `shasum -a 256 -c SHA256SUMS` from this directory.
