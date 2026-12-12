# PIT audit for named group results

The change to `TaskGroupResult.resultOf(String)` removes a call to `resultAt`. The focused
run covers the whole `TaskGroupResult` class so both access paths and their error handling
remain under test. The test scope includes all core callers with the usual `*LincheckTest`
exclusion from `core/pom.xml`. The optional JMH module supplies no correctness evidence.

The first attempt stopped during baseline coverage in `ParRuntimeQuiescenceTest`.
That class passed on its own. The retry produced 30 `KILLED` and 2 `SURVIVED`. Both
survivors let the backing list report an invalid position, masking a missing `checkIndex`
call or a changed upper bound. `SynchronousExecutionTest.groupKeepsTypedShapeKeysAndNullableCombine`
now also checks the group size in the diagnostic for both invalid positions.

**Pass.** The fresh run on JDK 25.0.2 with PIT 1.30.2 and no history input produced 32
`KILLED` and zero other statuses. The strengthened test caught both previous survivors.
The [run record](2026-12-12-group-result-lookup/run-meta/final.txt) gives the revision,
command and mutators. The [raw report](2026-12-12-group-result-lookup/reports/final.xml),
[console log](2026-12-12-group-result-lookup/logs/final.log.gz) and
[checksums](2026-12-12-group-result-lookup/SHA256SUMS) cover the final run.
