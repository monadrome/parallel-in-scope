You are one independent reviewer in the llm-review-bench benchmark.

Review the change from 9bbeee488fddde0706e8a17e64407ad1e82c4619 to a9e70cd5e5528a0e8e2e3dba68c8f17eca033100. The current working directory is a
read-only git worktree snapshot at the head commit. The unified diff is at /Users/linqh/IdeaProjects/parallel-in-scope-new/.worktrees/join-policy-await-all/.review-benchmark/runs/join-policy-await-all-a9e70cd5-20261129-022546-dfb0bb/inputs/diff.patch;
the shared context is at /Users/linqh/IdeaProjects/parallel-in-scope-new/.worktrees/join-policy-await-all/.review-benchmark/runs/join-policy-await-all-a9e70cd5-20261129-022546-dfb0bb/inputs/context.md. Do not modify the snapshot. Do not read
benchmark gold labels, adjudication records, or other reviewers' output.

Return exactly one JSON object and nothing else (no Markdown fences, no prose):

{
  "summary": "one short paragraph describing the review",
  "findings": [
    {
      "file": "repository-relative/path.ext",
      "lineStart": 123,
      "lineEnd": 130,
      "title": "short defect title",
      "trigger": "concrete input, interleaving, or condition that reaches the defect",
      "consequence": "observable failure or contract violation",
      "evidence": "code path with file:line references",
      "severity": "P0|P1|P2|P3",
      "confidence": 0.0,
      "suggestedFix": "actionable fix"
    }
  ]
}

Rules:
- Report only defects introduced or materially exposed by this change.
- Every finding must have a concrete trigger and a user-observable consequence.
- Cite repository-relative files and the line range in the head snapshot.
- confidence is a number from 0 to 1.
- At most 20 findings. Return {"summary":"...","findings":[]} when you find
  nothing; do not return an empty response or prose.
- Do not include shell commands, patches, or hidden reasoning outside the JSON object.

## Shared context (verbatim, immutable)

# Review context, round 5: assurance promotion, PIT dispositions, ledger

Range: 9bbeee48 .. a9e70cd5 on branch feat/join-policy-await-all (PR #88):

- d1f3dd7a `test: promote join-policy contract regressions C-0008 and C-0009` adds two classes to
  `verification/contract-tests/` (you may read that suite; this is an independent review).
- 0c09311a `docs: record the join-policy PIT run at the assurance head` updates
  `verification/pit-audit/2026-11-28-join-policy.md` and its evidence directory.
- 80bd994e / a9e70cd5 replace the delivery ledger record (round 4 finding codex:0: the first record
  missed later commits).

Please do all of the following and state each verdict explicitly:

1. Promotion integrity: compare each promoted class with its sealed candidate below. Only the
   package, class name, `@Tag`, imports, and visibility may differ; the precondition state,
   operation sequence, observation window, and every assertion must be unchanged. Check the suite's
   conventions in `verification/contract-tests/AGENTS.md`. Verdict per class: APPROVE or REJECT.
2. PIT dispositions: for each of the four `TIMED_OUT` entries in
   `verification/pit-audit/2026-11-28-join-policy/reports/head-9bbeee48.xml`, check the record's
   liveness mechanism against the source of `TaskGroup` and the focused rerun XML
   (`reports/focused-timeouts.xml`, where each is `KILLED`). Verdict per mutant: APPROVE or REJECT
   the disposition `EXPECTED_MUTATION_LIVENESS`.
3. Check the PIT record's counts and the claim that every SURVIVED/NO_COVERAGE entry is on a line
   this branch did not modify (`git diff -U0 729cb874 HEAD`).
4. Check the new ledger record against `git log 729cb874..HEAD` minus the ledger commit itself.
5. Confirm none of these commits changes library behavior.

## Sealed candidate CONTRACT-TDD-013

```java
package io.github.monadrome.parallelinscope.assurance;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Candidate CONTRACT-TDD-013, contract C-6.
 *
 * <p>Precondition: a ParRuntime with one registered default Par and an AWAIT_ALL group with a 30
 * second group deadline.
 *
 * <p>Operation sequence: declare a member with a 200 millisecond TaskOptions timeout and a sibling
 * that inherits the group deadline, both blocking, then runAll.
 *
 * <p>Observation points: each member's terminal result, the group termination, and the elapsed time
 * of runAll. The elapsed-time assertion uses a 10 second absence window against the 30 second group
 * deadline.
 *
 * <p>Assertions: the member's own deadline cancels the whole group; both members end CANCELLED with
 * DEADLINE_EXCEEDED and termination() is CANCELLED with DEADLINE_EXCEEDED.
 *
 * <p>Uncertainty: none; both members acknowledge cancellation through Checkpoints.checkAwait.
 */
public final class ContractTdd013GroupMemberDeadlineCancelsGroupTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shorterMemberDeadlineCancelsTheWholeGroup() {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        CountDownLatch block = new CountDownLatch(1);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("exec-013"), executor)
                .defaultPar(ParId.of("exec-013"))
                .build()) {
            Par par = runtime.defaultPar();
            long start = System.nanoTime();
            TaskGroupResult<Void> result = runtime.group("CONTRACT-TDD-013", Duration.ofSeconds(30))
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .par(TaskKey.named("short-013"), par, TaskOptions.timeout(Duration.ofMillis(200)), () -> {
                        Checkpoints.checkAwait(block);
                        return "x";
                    })
                    .par(TaskKey.named("other-013"), par, () -> {
                        Checkpoints.checkAwait(block);
                        return "y";
                    })
                    .runAll();
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;

            assertThat(elapsedMillis).isLessThan(10_000L);
            assertThat(result.resultOf("short-013").termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(result.resultOf("short-013").cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.DEADLINE_EXCEEDED);
            assertThat(result.resultOf("other-013").termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(result.resultOf("other-013").cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.DEADLINE_EXCEEDED);
            assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
            assertThat(result.termination().cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.DEADLINE_EXCEEDED);
        } finally {
            block.countDown();
            executor.shutdownNow();
        }
    }
}
```

## Sealed candidate CONTRACT-TDD-018

```java
package io.github.monadrome.parallelinscope.assurance;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Candidate CONTRACT-TDD-018, contract C-9.
 *
 * <p>Precondition: a ParRuntime with one registered default Par used for both outer and nested
 * batches.
 *
 * <p>Operation sequence: run an AWAIT_ALL outer batch whose element 0 runs a nested batch without a
 * joinPolicy call; then run a FAIL_FAST outer batch whose element 0 runs a nested AWAIT_ALL batch.
 *
 * <p>Observation points: the nested batch's element results and the outer batch's termination.
 *
 * <p>Assertions: a nested scope without its own joinPolicy defaults to FAIL_FAST (its sibling ends
 * CANCELLED with ABORTED_BY_FAIL_FAST and never runs) while the AWAIT_ALL outer scope still
 * succeeds; an AWAIT_ALL scope nested in a FAIL_FAST scope keeps AWAIT_ALL among its own members
 * while the enclosing scope is not cancelled.
 *
 * <p>Uncertainty: none; parallelism(1) makes the unsubmitted sibling deterministic in the first
 * nested scenario.
 */
public final class ContractTdd018PerScopePolicyTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void policyIsDeclaredPerScopeAndNeverInherited() {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("exec-018"), executor)
                .defaultPar(ParId.of("exec-018"))
                .build()) {
            Par par = runtime.defaultPar();

            AtomicInteger nestedSecondRan = new AtomicInteger();
            AtomicReference<TaskBatchResult<String>> nestedRef = new AtomicReference<>();
            TaskBatchResult<String> outerAwaitAll = par.map(
                    List.of(0, 1),
                    outerElement -> {
                        if (outerElement == 0) {
                            nestedRef.set(par.map(
                                    List.of("a", "b"),
                                    innerElement -> {
                                        if (innerElement.equals("a")) {
                                            throw new IllegalStateException("CONTRACT-TDD-018-inner");
                                        }
                                        nestedSecondRan.incrementAndGet();
                                        return "b-value";
                                    },
                                    BatchOptions.timeout("CONTRACT-TDD-018-inner", Duration.ofSeconds(30))
                                            .parallelism(1)));
                            return "outer-0";
                        }
                        return "outer-1";
                    },
                    BatchOptions.timeout("CONTRACT-TDD-018-outer", Duration.ofSeconds(30))
                            .joinPolicy(JoinPolicy.AWAIT_ALL));

            TaskBatchResult<String> nested = nestedRef.get();
            assertThat(nested).isNotNull();
            assertThat(nested.results()).hasSize(2);
            assertThat(nested.results().get(0).termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
            assertThat(nested.results().get(1).termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(nested.results().get(1).cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
            assertThat(nestedSecondRan.get()).isZero();
            assertThat(nested.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
            assertThat(outerAwaitAll.termination().kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
            assertThat(outerAwaitAll.results().get(0).termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
            assertThat(outerAwaitAll.results().get(1).termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);

            AtomicReference<TaskBatchResult<String>> nestedAwaitAllRef = new AtomicReference<>();
            TaskBatchResult<String> outerFailFast = par.map(
                    List.of(0, 1),
                    outerElement -> {
                        if (outerElement == 0) {
                            nestedAwaitAllRef.set(par.map(
                                    List.of("a", "b"),
                                    innerElement -> {
                                        if (innerElement.equals("a")) {
                                            throw new IllegalStateException("CONTRACT-TDD-018-inner-await");
                                        }
                                        return "b-value";
                                    },
                                    BatchOptions.timeout("CONTRACT-TDD-018-inner-await", Duration.ofSeconds(30))
                                            .joinPolicy(JoinPolicy.AWAIT_ALL)));
                            return "outer-0";
                        }
                        return "outer-1";
                    },
                    BatchOptions.timeout("CONTRACT-TDD-018-outer-failfast", Duration.ofSeconds(30)));

            TaskBatchResult<String> nestedAwaitAll = nestedAwaitAllRef.get();
            assertThat(nestedAwaitAll).isNotNull();
            assertThat(nestedAwaitAll.results()).hasSize(2);
            assertThat(nestedAwaitAll.results().get(0).termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
            assertThat(nestedAwaitAll.results().get(1).termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
            assertThat(nestedAwaitAll.results().get(1).termination().value()).isEqualTo("b-value");
            assertThat(nestedAwaitAll.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
            assertThat(outerFailFast.termination().kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
            assertThat(outerFailFast.results().get(0).termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
            assertThat(outerFailFast.results().get(1).termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
        } finally {
            executor.shutdownNow();
        }
    }
}
```
