# Mutation checks for frozen batch and group reads

This run covers both changed classes in full, including the name lookup, success checks,
failure selection and shared outcome counter. The counter receives the batch elements or
all keyed group tasks, including a declared combine. A caller can cancel the scope after
every element succeeded. `AggregateReadRuleTest` checks that case and the combine's
cancellation separately.

**Pass.** PIT 1.30.2 on JDK 25.0.2 produced 26 `KILLED` mutations in `TaskBatchResult`
and 30 in `TaskGroupResult`. All other statuses were zero. The test scope included all
core tests with the configured Lincheck exclusion. The run used no history input.
The optional benchmarks supplied no mutation evidence.

The [earlier group lookup audit](2026-12-12-group-result-lookup.md) predates the shared
counter. Use this run for the current implementation. The
[run record](2026-12-12-aggregate-reads/run-meta/final.txt) gives the revision, command,
mutators and environment. The [raw XML](2026-12-12-aggregate-reads/reports/final.xml),
[log](2026-12-12-aggregate-reads/logs/final.log.gz) and
[checksums](2026-12-12-aggregate-reads/SHA256SUMS) cover the same run.
