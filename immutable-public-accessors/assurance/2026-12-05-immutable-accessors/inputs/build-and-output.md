# Build information and output rules for the isolated test generator

- Language and baseline: Java 8 source level for tests is not required; tests compile with JDK 25,
  `--release 8` is applied to production only. Use Java 8 compatible syntax anyway (no `var`,
  records, or text blocks).
- Test framework: JUnit Jupiter 5 (`org.junit.jupiter.api.Test`), AssertJ (`org.assertj.core.api.Assertions`),
  Awaitility available. Guava (`com.google.common.collect.*`) is on the classpath.
- Package for every candidate: `assurance.immutableaccessors` (a package other than the library's,
  so only public API is reachable).
- The library API is the sanitized view under `api/`; method bodies are hidden. Use only public
  types and members shown there.
- Executors you create must be shut down in a `finally` block or `@AfterEach`.
- Each candidate test method carries a stable ID `CONTRACT-TDD-NNN` (three digits, starting at 001)
  in a `@DisplayName("CONTRACT-TDD-NNN ...")` annotation, and names the contract ID it covers (C-001..C-009).
- Output files:
  - `candidates/ImmutableAccessorsContractTest.java` (one or more test classes are allowed).
  - `candidates/plan.md`: for each candidate ID, the contract ID, precondition state, operation
    sequence, observation points, assertions, and uncertainties.
- Run command used later by the verifier (you do not run it): `mvn test -Dtest='<ClassName>#<methodName>'`.
