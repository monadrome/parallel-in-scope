# Hidden Contract Regression Tests

Applies to `verification/contract-tests/`. Follow the root delivery and review routes for changes.

## Visibility

Only assurance promotion, independent review and hidden-suite maintenance may inspect
the suite or its output. Follow [hidden contract recovery](../../contributing/delivery.md#hidden-contract-recovery)
for the automatic handoff and the separate, restricted contract summary.

## Module conventions

The promotion step of Contract-Derived Verification
([delivery rules](../../contributing/delivery.md#contract-derived-verification)) decides which
candidates are eligible and keeps the audit artifacts for each addition; the contributor's workflow
carries it out.
Assign the next unused four-digit contract ID. Name the class `Cnnnn<Subject>ContractTest`, put
`@Tag("C-nnnn")` immediately above it, and keep the two IDs equal. Contract IDs are unique across
classes; one class may contain several tests for its contract. Every class must have at least one
passing, non-skipped testcase in the canonical `TEST-<FQCN>.xml` Surefire report produced by the
explicit suite run. The testcase `classname` must equal the source file's fully qualified class name
and its method name must be non-empty. Tests exercise public behavior only.

Keep this module out of the default reactor and core test sources. Run its checks explicitly:

```bash
python3 scripts/check-contract-tests.py
mvn -Pcontract-tests -pl verification/contract-tests spotless:apply
mvn -Pcontract-tests -pl verification/contract-tests -am clean test
python3 scripts/check-contract-tests.py --reports verification/contract-tests/target/surefire-reports
```

Promoting every candidate was rejected because duplicate, unstable, and wrong-assumption candidates
would turn assurance output into noise. Hiding through untracked or encrypted files was rejected
because independent verification and CI could not reproduce the suite from the development line.
