package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class JoinAndRecoveryPropertyTest {
    @Test
    void firstNonSuccessOrFullSettlementDecidesEachPrefix() {
        for (JoinPolicy policy : JoinPolicy.values()) {
            for (int prebound = 0; prebound <= 3; prebound++) {
                for (int word = 0; word < 27; word++) {
                    checkJoin(policy, prebound, word);
                }
            }
        }
    }

    private static void checkJoin(JoinPolicy policy, int prebound, int word) {
        List<SettableFuture<Object>> tasks =
                List.of(SettableFuture.create(), SettableFuture.create(), SettableFuture.create());
        CancellationToken token = CancellationToken.create();
        var timer = new ManualClock().scheduler();
        var submission = SettableFuture.create();
        ListenableFuture<?> drained = null;
        boolean failed = false;
        int digits = word;
        for (int count = 0; count <= tasks.size(); count++) {
            if (count == prebound) drained = ScopeJoin.bind(token, tasks, submission, timer, policy);
            if (count >= prebound) {
                assertThat(drained).isNotNull();
                String input = "policy=" + policy + ", word=" + word + ", prebound=" + prebound + ", settled=" + count;
                if (failed && policy == JoinPolicy.FAIL_FAST) {
                    assertThat(token.state()).as(input).isEqualTo(CancellationToken.State.FAIL_FAST);
                    assertThat(drained.isDone()).as(input).isTrue();
                    assertThat(submission.isCancelled()).as(input).isTrue();
                    for (int i = count; i < tasks.size(); i++)
                        assertThat(tasks.get(i).isCancelled()).as(input).isTrue();
                    return;
                }
                boolean complete = count == tasks.size();
                assertThat(token.state())
                        .as(input)
                        .isEqualTo(complete ? CancellationToken.State.COMPLETED : CancellationToken.State.RUNNING);
                assertThat(drained.isDone()).as(input).isFalse();
                for (int i = count; i < tasks.size(); i++)
                    assertThat(tasks.get(i).isDone()).as(input).isFalse();
                if (complete) {
                    submission.set(null);
                    assertThat(drained.isDone()).as(input).isTrue();
                    return;
                }
            }
            int outcome = digits % 3;
            digits /= 3;
            failed |= outcome != 0;
            if (outcome == 0) tasks.get(count).set(count);
            else if (outcome == 1) tasks.get(count).setException(new IllegalStateException());
            else tasks.get(count).cancel(false);
        }
    }

    @Test
    @SuppressWarnings("OverrideThrowableToString") // Count accidental rendering, including by adapters.
    void aggregationDoesNotRenderPreservedFailuresOrChangeTheirIdentity() {
        for (boolean wrapped : List.of(false, true)) {
            for (boolean settled : List.of(false, true)) {
                AtomicInteger renders = new AtomicInteger();
                var failure = new IllegalStateException() {
                    @Override
                    public String toString() {
                        renders.incrementAndGet();
                        return "failure";
                    }
                };
                var source = ExecutionPhaseHintFuture.<Integer>create(() -> {
                    throw failure;
                });
                ListenableFuture<Integer> input =
                        wrapped ? Task.of("source", CancellationToken.create(), source) : source;
                if (settled) source.run();
                var all = ScopeJoin.allSettled(List.of(input, Futures.immediateFuture(1)));
                assertThat(all.isDone()).isEqualTo(settled);
                if (!settled) source.run();
                assertThat(all.isDone()).isTrue();
                assertThat(FailurePreservingFuture.settledResult(source).throwable())
                        .isSameAs(failure);
                assertThat(renders).hasValue(0);
            }
        }
    }

    @Test
    @SuppressWarnings("ReferenceEquality") // Self-suppression is an identity check.
    void recoveryVisitsEveryTaskAndSuppressesEachDistinctCauseOnce() {
        for (int word = 0; word < 125; word++) {
            var original = new IllegalStateException("startup");
            var previous = new IllegalStateException("previous");
            original.addSuppressed(previous);
            Throwable[] failures = {
                null, original, previous, new IllegalStateException("previous"), new AssertionError("error")
            };
            List<Throwable> expected = new ArrayList<>(List.of(previous));
            List<Integer> visits = new ArrayList<>();
            List<FailurePreservingFuture<?>> tasks = new ArrayList<>();
            int digits = word;
            for (int i = 0; i < 3; i++) {
                Throwable error = failures[digits % 5];
                digits /= 5;
                if (error != null && error != original && !expected.contains(error)) expected.add(error);
                int index = i;
                tasks.add(new FailurePreservingFuture<Integer>() {
                    @Override
                    protected String pendingToString() {
                        return "item";
                    }

                    @Override
                    protected void interruptTask() {
                        visits.add(index);
                        if (error != null) PreparedStates.throwUnchecked(error);
                    }
                });
            }
            new ParRuntime.Admission().cancelPrepared(tasks, original);
            assertThat(visits).as("word=%s", word).containsExactly(0, 1, 2);
            assertThat(tasks).allSatisfy(task -> assertThat(task.isCancelled()).isTrue());
            assertThat(original.getSuppressed()).as("word=%s", word).containsExactlyElementsOf(expected);
        }
    }

    @Test
    void failedDiagnosticDeliveryDoesNotPoisonLaterMessages() {
        for (int rejected = 0; rejected < 4; rejected++) {
            for (int broken = 0; broken < 4; broken++) {
                int refusal = rejected;
                AtomicInteger attempts = new AtomicInteger();
                List<Integer> handled = new ArrayList<>();
                List<Integer> expected = new ArrayList<>();
                try (var delivery = new Announcements(command -> {
                    if (attempts.getAndIncrement() == refusal) throw new RejectedExecutionException();
                    command.run();
                })) {
                    for (int i = 0; i < 5; i++) {
                        int message = i;
                        boolean fail = i == broken;
                        if (i != rejected && !fail) expected.add(i);
                        delivery.deliver(() -> {
                            if (fail) throw new IllegalStateException();
                            handled.add(message);
                        });
                    }
                }
                assertThat(attempts).hasValue(5);
                assertThat(handled)
                        .as("rejected=%s broken=%s", rejected, broken)
                        .isEqualTo(expected);
            }
        }
    }
}
