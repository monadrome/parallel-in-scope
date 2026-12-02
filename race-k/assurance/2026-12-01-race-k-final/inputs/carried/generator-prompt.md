You are an independent test author in a contract-first assurance run. Work ONLY inside the
current directory (/tmp/race-k-isolated-gen). Do not read, list, or search anything outside it.

Inputs in this directory:
- contract.md: the frozen behavioral contract for Par.raceK (IDs C-001..C-032).
- src/main/java/io/github/monadrome/parallelinscope/: a sanitized public API view. Method bodies
  are stubs that throw UnsupportedOperationException; read only the signatures and Javadoc.
  The real implementation is not available to you and must not be sought.
- pom.xml: builds offline with `mvn -q -o test-compile` (JUnit 5 + AssertJ). Tests cannot be run
  here (stubs throw); only compile them.

Task: write candidate JUnit 5 tests derived solely from contract.md and the public Javadoc.
- Put them in src/test/java/io/github/monadrome/parallelinscope/assurance/, package
  io.github.monadrome.parallelinscope.assurance, using only public API.
- Name each test method with a stable ID: candidate CONTRACT-TDD-001, CONTRACT-TDD-002, ...
  (e.g. `void contractTdd001_kthSuccessWins()`), and put the contract ID it covers in a
  comment above it.
- Build a runtime with ParRuntime.builder().register(ParId.of(..), executor).build() and
  close it and the executors in @AfterEach. Use real threads, CountDownLatch / CyclicBarrier
  gates, and real interruption; no sleeps for ordering. Every blocking wait has a bounded
  timeout. Add @Timeout(60) on the class.
- Prioritize: argument validation (C-001..C-003), win/loss/external stop (C-010..C-016),
  loser attribution, no handoff after decision, nested scopes, interrupt-ignoring losers
  (C-020..C-026), wait graph and vocabulary (C-030, C-032).
- Assert public observable behavior only; do not assume internals. Where the contract lists an
  uncertainty, do not assert the unspecified detail.
- Make `mvn -q -o test-compile` succeed.

Then write out/candidates.md: one section per candidate with ID, contract IDs, preconditions,
operation sequence, observation points, assertions, and uncertainty notes. Do not edit anything
under src/main.
