package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.base.VerifyException;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Kernel lifecycle of one adopted member, below the group API. */
class AdoptedSourceTest {

    private static TaskExecutionContext prepared(ExecutionExitTracker tracker) {
        MultiTaskContext unit = MultiTaskContext.resolve(MultiTaskContext.resolution(
                TaskOptions.timeout(Duration.ofSeconds(5)).spec("adopted"), 1));
        return new TaskExecutionContext(unit, 0, System.nanoTime(), tracker.register(unit));
    }

    @Test
    void completedGuavaSuccessPublishesTheValueImmediately() throws Exception {
        SettableFuture<String> source = SettableFuture.create();
        source.set("value");
        AdoptedSource adopted = new AdoptedSource("adopted", source);
        adopted.attach(prepared(ExecutionExitTracker.create(1)));

        adopted.connect();

        assertThat(adopted.mirror().isDone()).isTrue();
        assertThat(adopted.mirror().get()).isEqualTo("value");
    }

    @Test
    void exitListenerErrorCannotPreventDeliveryOfAnAdoptedFailure() {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        SettableFuture<String> source = SettableFuture.create();
        AdoptedSource adopted = new AdoptedSource("adopted", source);
        adopted.attach(prepared(tracker));
        adopted.connect();
        AssertionError listenerError = new AssertionError("exit listener");
        tracker.executionExit()
                .addListener(
                        () -> {
                            throw listenerError;
                        },
                        Runnable::run);
        RuntimeException original = new RuntimeException("source");
        assertThatThrownBy(() -> source.setException(original)).isSameAs(listenerError);
        assertThat(adopted.mirror().isDone()).isTrue();
        assertThatThrownBy(() -> adopted.mirror().get()).hasCauseReference(original);
    }

    @Test
    void abandoningAPreparedSourceReleasesItsExecutionSlotOnceTheSourceSettles() {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        SettableFuture<String> source = SettableFuture.create();
        AdoptedSource adopted = new AdoptedSource("adopted", source);
        adopted.attach(prepared(tracker));

        IllegalStateException failure = new IllegalStateException("admission failed");
        new TaskGroupPreparation.RunBindings(new Callable<?>[1], new AdoptedSource[] {adopted}, null).discard(failure);
        assertThat(failure.getSuppressed()).isEmpty();

        assertThat(source.isCancelled()).isTrue();
        assertThat(adopted.mirror().isCancelled()).isTrue();
        assertThat(tracker.isDone()).isTrue();
    }

    @Test
    void aPendingMirrorNamesItsAdoptedMember() {
        AdoptedSource adopted = new AdoptedSource("adopted", SettableFuture.create());

        assertThat(adopted.mirror().toString()).contains("status=PENDING", "member='adopted'");
    }

    @Test
    void cancellationAlreadyRunningOnAnotherThreadCannotFailCallerRecovery() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CompletableFuture<Void> cancelling = new CompletableFuture<>();
        CompletableFuture<Void> resume = new CompletableFuture<>();
        try (ParRuntime runtime =
                ParRuntime.builder().recordScopeLifecycleMetrics().build()) {
            SettableFuture<Integer> source = SettableFuture.create();
            source.addListener(
                    () -> {
                        cancelling.complete(null);
                        resume.join();
                        throw new AssertionError("request cancellation");
                    },
                    Runnable::run);
            AdoptedSource adopted = new AdoptedSource("input", source);
            adopted.attach(prepared(ExecutionExitTracker.create(1)));
            adopted.connect();
            var pending = worker.submit(() -> adopted.mirror().cancel(true));
            cancelling.get(3, TimeUnit.SECONDS);

            var counts = runtime.scopeLifecycleMetrics().scope(ParRuntimeStats.Kind.GROUP);
            var attempt = new ScopeLifecycleMetrics.Attempt(counts, new ScopeTiming());
            var admission = new ParRuntime.Admission(attempt);
            var primary = new IllegalStateException("startup");
            admission.observeCancellation(adopted.mirror(), () -> {
                resume.complete(null);
                try {
                    assertThat(pending.get(3, TimeUnit.SECONDS)).isTrue();
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
                admission.recover(primary, () -> adopted.mirror().cancel(true));
            });
            attempt.finish(false);
            assertThat(counts.cleanupAttempts()).isOne();
            assertThat(counts.cleanupFailures()).isZero();
        } finally {
            resume.complete(null);
            worker.shutdownNow();
            assertThat(worker.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void abandoningAnUnattachedSourceCancelsOnceAndPrecludesConnection() {
        SettableFuture<Integer> source = SettableFuture.create();
        AdoptedSource adopted = new AdoptedSource("input", source);
        adopted.abandon(new IllegalStateException("startup"));
        assertThat(source.isCancelled()).isTrue();
        assertThat(adopted.mirror().isCancelled()).isTrue();
        assertThatThrownBy(adopted::connect)
                .isInstanceOf(VerifyException.class)
                .hasMessageContaining("already claimed");
    }

    @Test
    void attachmentRequiresATrackedSlotAndConnectionRequiresAnUnclaimedOne() {
        AdoptedSource adopted = new AdoptedSource("input", SettableFuture.create());
        assertThatThrownBy(() -> adopted.attach(PreparedStates.singleTaskContext("input")))
                .isInstanceOf(VerifyException.class)
                .hasMessageContaining("execution slot");
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        TaskExecutionContext context = prepared(tracker);
        adopted.attach(context);
        ExecutionRecord record = com.google.common.base.Verify.verifyNotNull(context.executionRecord());
        assertThat(record.claim()).isTrue();
        try {
            assertThatThrownBy(adopted::connect)
                    .isInstanceOf(VerifyException.class)
                    .hasMessageContaining("already left UNCLAIMED");
        } finally {
            record.exited();
        }
    }

    @Test
    void abandoningAConnectedSourceLeavesItToTheGroup() {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        SettableFuture<String> source = SettableFuture.create();
        AdoptedSource adopted = new AdoptedSource("adopted", source);
        adopted.attach(prepared(tracker));
        adopted.connect();

        adopted.abandon(new IllegalStateException("startup"));

        assertThat(source.isCancelled()).isFalse();
        assertThat(tracker.isDone()).isFalse();
        source.set("value");
        assertThat(tracker.isDone()).isTrue();
    }
}
