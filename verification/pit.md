# PIT verification

This is the execution and acceptance policy for mutation verification. Read it
for executable production changes (including refactors), mutation-relevant test
or helper changes, toolchain or build/PIT configuration changes, and investigation
of PIT results. Build configuration remains in [pom.xml](../pom.xml);
review requirements remain in Adversarial Review in the root
[AGENTS.md](../AGENTS.md#adversarial-review).

The default mutation scope is the core library in `core/`. Standalone consumer
and example modules (`demo/`, `integrations/`, and
`verification/maven-central-consumer/`) are outside PIT unless the user
explicitly requests a broader scope. Validate those modules through their own
tests and the runtime-consumer matrix; for a consumer-only change, record PIT as
`skipped` with this scope rule as the reason. The `blocking-queues` artifact lives
in its own repository and is outside core PIT scope.

## Decide applicability and scope <a id="pit-scope"></a>

For a PR, select **100% of the added or changed executable core methods** from
the merge base with the target branch to the proposed head. Include every mutation
site in each selected method, including unchanged lines. This is a selection rule.
The [acceptance criteria](#pit-dispositions) apply to the results regardless of
the class score. Whole classes often bring unrelated work into a PR. Restricting
mutation to edited lines can miss a guard elsewhere in the same method.

Before running PIT, record the affected contract, selected methods or classes,
tests and rationale. Apply all matching rows. The method scope applies only to
PRs. Outside PRs, including direct delivery and standalone investigations,
select the full production classes containing the methods identified below.

| Change | Required scope |
|---|---|
| Production behavior or a behavior-preserving refactor | Include changed methods, constructors, initializers and nested or generated implementations. Include tests of the affected contracts. |
| Shared cancellation, context, scheduling, executor binding, or lifecycle mechanism | Include affected collaborator methods and caller-facing tests even when their files did not change. |
| Tests or helpers that strengthen, replace, remove, or otherwise change mutation evidence | Select the production methods whose evidence changed, even for a test-only PR. Include the remaining tests for that contract. |
| Dependency, JDK, compiler, test framework, or PIT configuration | Assess affected behavior and previous evidence. Run fresh analysis over affected classes. Use the broader core scope below if the impact is unclear. |
| Documentation, formatting, or a demonstrably non-executable annotation/comment change | PIT may be skipped with a concrete reason. Assess annotation changes for generated behavior or changed test discovery first. |
| Deleted code or code with no applicable mutation sites | Verify remaining callers and behavior with relevant tests. Mutate affected executable collaborators where applicable. Report absent mutation sites explicitly. |

Check `NO_COVERAGE` and survivors for missing tests or collaborators. Expand only
where evidence is missing or stale. If the impact of a change cannot be bounded
to methods, include the containing classes or the affected core partition.
Reassess callers when a collaborator or an incoming commit changes the mechanism.
Verify each reimplementation against its own tests and mutation results.

Reverse verification (revert the fix, watch the regression go red) covers only the
changed lines; review plus per-fix reverse verification can miss zero coverage on a
critical path. Mutation testing asks whether the tests detect behavior changes
across the scope. The two complement each other, and neither substitutes for the
other.

A broader core run selects the production classes directly in the root package
and their relevant root-package tests. The POM's default
package wildcard can include subpackages: do not use it as an implicit core-only
scope. Queue behavior belongs to the standalone
[blocking-queues](https://github.com/monadrome/blocking-queues) repository and follows
its own verification policy; unrelated changes do not require a queue sweep.

Use focused runs during iteration. Before accepting a cross-cutting change,
verify the complete affected scope. A maintainer can request a broader audit.
This policy adds no scheduled CI job and grants no release build permission.

### PR execution and stopping rule <a id="pit-pr-execution"></a>

Run the selected scope once per set of relevant inputs, together or in documented
batches. One complete run with supported dispositions suffices. Preserve valid
evidence for unaffected methods. After a fix, test change or scope correction,
run only the affected methods and tests, subject to the freshness rules below.

For a timeout, allow **one focused rerun** on unchanged inputs to establish the
cause. Group related timeouts. Splitting a stalled partition counts as that retry.
Do not start another retry from the rerun. If evidence remains inconclusive, stop
and report the affected sites and blocker. Continue independent partitions.
Never repeat a run to improve its score or turn a timeout green.

### Partition long-running core runs

When a core run stalls in a mutation worker, split the selected scope by
production class or by a small contract group and run the partitions serially in
the same checkout. Keep each partition's command, XML, log, and metadata under
its own directory; do not let a later partition overwrite an earlier result.
Use explicit `targetClasses` and `targetTests` for every partition. A timeout or
missing XML makes that partition `inconclusive`; it does not make the remaining
partitions pass. Retain the raw timeout even when Maven exits successfully.
For PRs, [count the split as the focused rerun](#pit-pr-execution). For other
runs, retry a stalled partition once after addressing the cause. Continue
with independent partitions in either case.

For example, a focused partition can be run with the same explicit mutator set:

```bash
mvn -o -Ppitest -pl core test-compile org.pitest:pitest-maven:1.31.1:mutationCoverage \
  '-DtargetClasses=io.github.monadrome.parallelinscope.ExecutionPhaseHintFuture*' \
  '-DtargetTests=io.github.monadrome.parallelinscope.TaskTerminationTest*,io.github.monadrome.parallelinscope.CallableReferenceReleaseTest*' \
  '-Dmutators=CONDITIONALS_BOUNDARY,NEGATE_CONDITIONALS,INCREMENTS,INVERT_NEGS,NULL_RETURNS,FALSE_RETURNS,TRUE_RETURNS,PRIMITIVE_RETURNS,EMPTY_RETURNS,VOID_METHOD_CALLS'
```

Do not run Maven or PIT concurrently in one checkout. Archive the command and
raw counts before starting the next partition, and report the aggregate as
`pass` only when every required partition has complete XML and every exception
has a recorded disposition. A partitioned run is a way to isolate execution
failures; it does not relax the scope, freshness, or disposition requirements
above.

## Run against current code and tests

Run from the repository root with the build JDK and a green unmutated test suite.
Maven build, test, and PIT operations stay serial within one checkout. The PIT
goal does not compile sources; `test-compile` must precede it after any source
revert, restore, or edit. Use `clean test-compile` when deletions or renames could
leave stale class files.

Replace the example classes with the scope selected above. The trailing `*`
includes nested classes; comma-separated patterns allow multiple classes and
tests. Include every relevant contract test, not just the new regression test.

```bash
mvn -o -Ppitest -pl core test-compile org.pitest:pitest-maven:1.31.1:mutationCoverage \
  '-DtargetClasses=io.github.monadrome.parallelinscope.TouchedClass*' \
  '-DtargetTests=io.github.monadrome.parallelinscope.TouchedTest*,io.github.monadrome.parallelinscope.OtherContractTest*' \
  '-Dmutators=CONDITIONALS_BOUNDARY,NEGATE_CONDITIONALS,INCREMENTS,INVERT_NEGS,NULL_RETURNS,FALSE_RETURNS,TRUE_RETURNS,PRIMITIVE_RETURNS,EMPTY_RETURNS,VOID_METHOD_CALLS'
```

The explicit goal is required: `mvn -Ppitest` alone runs no mutation analysis.
The command is offline-safe when dependencies are already installed.
`targetClasses`, `targetTests`, and `mutators` are POM properties so command-line
overrides work; inline plugin values would shadow those overrides.

For a PR, narrow `targetClasses` first. Within that selection, use a list such as
`-DexcludedMethods=unchangedReader,unchangedWriter` only for names proven outside
scope across **all** selected types and overloads. Keep ambiguous names or split
the class selection. Include compiler-generated code for changed lambdas and
initializers. Check the XML by class, method and descriptor against the planned
scope. Explain any method without eligible sites and correct accidental omissions.
Filtering an XML report after execution saves no mutation work.

Core runs MUST include `VOID_METHOD_CALLS`: deleting an interrupt, execution-exit
notification, or resource release can expose a contract failure. The POM default
omits it to reduce equivalent queue mutants; that default is insufficient for a
core run. Document any additional exclusions and the behavior they leave unchecked.

Accept results only for the final relevant production code, tests, helpers, and
configuration. Re-run affected scope after any of these inputs changes, including
after rebase; an unchanged local patch alone does not establish freshness.
History-based reuse is optional iteration feedback, not final evidence: a final
verification run MUST use no history input. This avoids relying on incomplete
dependency invalidation.

For this multi-module build, a core PIT run writes `core/target/pit-reports/mutations.xml`
and HTML reports. Preserve the XML and logs for each batch before another run overwrites them.
That path is build output: a clean, a rebuild, or worktree removal deletes it, and a failed
rerun can leave an earlier file in place. A focused inline run MUST therefore keep its evidence
in a fresh directory unique to that run, discard any earlier report before starting, and
archive only an XML the current run produced. Because the plugin writes only XML and HTML, the
run MUST also redirect or tee the Maven console output into a log in that directory. A missing
XML makes the partition `inconclusive`; an earlier report is never evidence for it.
Cite the archived XML in later evidence and in any requested evaluation of PIT results.
The core profile keeps eight workers and a 60-second per-mutant timeout by default; recovery runs
may override `pitest.threads`, `pitest.timeoutConstant`, and `pitest.timeoutFactor` as effective
Maven properties, and should archive parent/minion PID, CPU, RSS, and state heartbeats alongside
the PIT log. Record the source
revision and any uncommitted input changes, command, JDK, scope, mutators, and
exclusions beside the results; report timestamps alone do not prove freshness.
The repeatable core runner is [scripts/run-pit-core.sh](../scripts/run-pit-core.sh), the
default for broad core partitions because it archives each batch's XML, log, monitor data, and run
metadata; durable evidence is kept under
[verification/pit-audit/](pit-audit/2026-10-31/README.md) with its per-batch XML,
logs, checksums, and run metadata. The build job runs
`python3 scripts/check-pit-inventory.py` after a clean install. To check locally,
run `mvn -pl core -am clean compile` first. An incremental build can leave deleted
classes behind.

Each compiled class directly in the core package MUST belong to exactly one of
batches A–E. The check includes anonymous and nested classes such as `Par$1`.
It MUST NOT count `package-info.class` or descend into subpackages. The runner's
`--list-batches` option prints the same selectors it passes to PIT. Use exact names
or trailing stars. Missing output, unsupported selectors and selectors matching
nothing fail the check. Fix the patterns in `batch_classes` and rerun the check.
A broad prefix such as `Par*` would also select `ParId` from a different batch.

Java filenames alone miss compiler-generated classes. This check verifies selection
without running PIT. Check the current XML for actual mutations and use explicit
`targetClasses` in a focused run for any omitted class.

## Interpret every raw status

Keep PIT's raw statuses and counts. MUST NOT relabel timeouts or memory failures
as `KILLED`, or infer a pass from Maven's exit status or a headline mutation score.

| Raw status | Required interpretation and action |
|---|---|
| `KILLED` | A test detected the mutation. Inspect the assertion or failure when using it as evidence for a particular contract; an incidental failure may not protect that contract. |
| `SURVIVED` | A test ran but did not detect the mutation. Classify it using the dispositions below. |
| `NO_COVERAGE` | No selected test exercised the site. Check test selection first, then add a missing scenario or justify unreachable behavior. It is a gap until resolved. |
| `TIMED_OUT` | Inconclusive until logs and a focused reproduction attribute the timeout. Label a reproducible hang caused by the mutant itself as **expected mutation-induced liveness failure**; retain the raw status and explain the evidence. This label describes the mutant, not the unmutated production code, and never converts the entry to `KILLED` or a passing result. |
| `MEMORY_ERROR` | Inconclusive until investigated. Distinguish mutation-induced resource growth from a worker or environment limit; retain the raw status. |
| `NON_VIABLE` | The mutant could not load or execute as valid bytecode. Report separately; it supplies no test-strength evidence. Investigate if it affects the claimed scope. |
| `RUN_ERROR`, unknown, or other incomplete status | Investigate the worker/tool failure; affected evidence remains inconclusive. |

Missing XML, an interrupted or partial run, zero evaluated mutants for a claimed
executable scope, or an unaccounted expected class or method cannot establish a
pass. Record genuinely absent mutation sites as a reasoned skip. For timeouts,
follow the [PR](#pit-pr-execution) or partition rule above. For other failures,
retry only after correcting the cause or once for a known transient.

## Dispositions and completion <a id="pit-dispositions"></a>

Every `SURVIVED` and `NO_COVERAGE` entry MUST have a disposition with evidence.
Identify it by class, method, mutator, mutation description, and the matching XML
entry. Group entries only when the same argument applies to every member. Use
symbols and report artifacts instead of source-path line numbers in durable prose.

- **Missing scenario or weak assertion:** add a contract-level test and rerun.
  Verify the intended mutant is now detected. For a regression test, also perform
  the fix-only reverse verification required by AGENTS.md. A strengthened test
  asserts the mechanism, not only the outcome:
  - A case about ordering forces the orders apart (let a later-declared task finish
    first) and establishes the order by observation, such as seeing futures
    terminate, rather than by timing inside executions.
  - An outcome that several mechanisms produce needs a distinguishing assertion: a
    non-success terminal also requires the expected fail-fast and zero submissions
    on the terminal executor; a `TIMEOUT` from a member budget also requires
    convergence well before the group deadline.
  - Bounded cleanup is proved with executions held unexited by a separate latch,
    observed through a bounded `Future.get`, with the finishing call on a
    controlled worker so a failure cannot hang the test.
  - Critical paths use real Guava futures and real `interrupt()` calls; a
    hand-written stub can spin or hang the mechanism under test (the "Historical
    lessons" of the [interruption contract](../design/interruption-contract.md)).
  - A replaced entry point's coverage does not carry over to its successor; the
    successor gets its own cancellation, rejection, and exit cases.
- **Equivalent:** show why original and mutated code have identical observable
  behavior for all contract-permitted inputs and relevant interleavings. One green
  example, several agreeing reviewers, or a high total score is not that proof.
  Report a proven equivalent mutant as equivalent, not as a gap: misreported gaps
  cost the reader's trust more than a missed report.
- **Unreachable:** name the enforcing invariant and show why the site cannot be
  reached through supported paths. Treat reachable error, cancellation, and
  cleanup paths as testable behavior rather than excluding them for convenience.
- **Unresolved gap or tool limitation:** retain the affected contract, evidence,
  impact, and next action. A confirmed defect or ineffective test blocks
  completion. A residual nonblocking limitation needs an explicit maintainer
  disposition; it is not a silent pass or an equivalent mutant.

Do not set a universal score threshold or suppress a mutant to raise the score.
A pass requires justified scope, complete current evidence, no unresolved
blocking gap and evidence-backed dispositions for all exceptions.
An unresolved execution failure is `blocked` or `inconclusive`, with the affected
scope named. A reasoned non-applicable check is `skipped`.

Include this compact record in the PR or commit message; design contracts keep no PIT
classifications ([documentation maintenance](../contributing/documentation.md#design-documents)):

- Applicability and contract/failure mode.
- Production and test scope, expansion rationale, mutators, exclusions, command,
  source/test/configuration revision, build JDK, and confirmation of no history input.
- XML/log locations and all raw status counts, separately for each batch.
- Dispositions, supporting test/proof, and the actual effect of each fix.
- Overall `pass`, `fail`, `blocked`, `inconclusive`, or `skipped`, with limitations.

The [issue runner](../design/issue-automation.md#execution-and-gates) checks report
presence, timestamp freshness, and raw result states; it does not prove scope
coverage, equivalence, or disposition quality. Its gate may count `TIMED_OUT` and
`MEMORY_ERROR` as detected according to PIT conventions. That machine gate is not
an all-`KILLED` result or a substitute for this policy's review. Runner rebase
exemptions describe its current automation, not permission to claim stale
evidence as final verification.

## Diagnosing concurrency results <a id="diagnosing-concurrency-results"></a>

Start with the observable failure. These investigations explain how to distinguish
missing assertions from scheduling effects. Recheck callers and reachability on the
current tree before reusing a disposition.

| Symptom | Next check | Evidence |
|---|---|---|
| A killed mutant now times out | Identify the first test to reach the mutated transition. Compare a focused run. A lost state write can leave close spinning, and another schedule can expose the same fault through an assertion. Preserve the raw outcome. | [WaitWindow investigation](pit-audit/2026-12-05-checkpoints-test-helper.md) |
| A helper stops exercising a branch | Find the test that still kills the mutation and explain the clock boundary it forces. A real wait can expire before the scope clock reaches its deadline. | [Checkpoint deadline test](pit-audit/2026-12-05-checkpoints-test-helper.md) |
| A quorum test sometimes passes | Force a tolerated miss before both successes and between them. Assert settlement order independently of submission order. | [BatchRaceKTest](pit-audit/2026-12-06-batch-racek-miss-ordering.md) |
| Both constant boolean returns survive | Trace every consumer, including library callbacks. In the race audit, consumers ignored the return while tally closure and cancellation still ran. Reopen the equivalence argument if a caller branches on it. | [QuorumRace dispositions](pit-audit/2026-12-06-batch-racek-miss-ordering.md) |
| A branch has no coverage | Trace supported entry points and validation before manufacturing an impossible state. A future constructor or call path can invalidate the argument. | [Quorum bounds](pit-audit/2026-12-06-batch-racek-miss-ordering.md) |

For a changed helper, compare individual mutants and their detecting tests. Totals can
hide an exchange of one lost detection for another. Keep the XML, run context and
disposition evidence required above. A short explanation cannot replace the original
evidence for a disputed timeout or an equivalence claim.
