package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.MoreExecutors;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Direct contract test of the per-task execution lifecycle slot's state machine. */
class ExecutionRecordTest {

    private static Stream<Named<Consumer<ExecutionRecord>>> terminalTransitions() {
        return Stream.of(
                Named.of("exited", slot -> {
                    assertThat(slot.claim()).isTrue();
                    slot.exited();
                }),
                Named.of("skipped", ExecutionRecord::skipped),
                Named.of("skipIfPending", ExecutionRecord::skipIfPending));
    }

    @ParameterizedTest
    @MethodSource("terminalTransitions")
    void throwingTerminalListenerStillReleasesTheSlot(Consumer<ExecutionRecord> transition) {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(2);
        ExecutionRecord slot = tracker.register(context());
        ExecutionRecord sibling = tracker.register(context());
        AssertionError failure = new AssertionError("terminal listener failed");
        slot.terminal()
                .addListener(
                        () -> {
                            // Release the other slot here so that an early release of this one becomes visible.
                            sibling.skipped();
                            assertThat(tracker.isDone()).isFalse();
                            throw failure;
                        },
                        MoreExecutors.directExecutor());

        assertThatThrownBy(() -> transition.accept(slot)).isSameAs(failure);
        assertThat(slot.terminal().isDone()).isTrue();
        assertThat(tracker.isDone()).isTrue();
    }

    @Test
    void claimWinsExactlyOnce() {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        ExecutionRecord slot = tracker.register(context());

        assertThat(slot.claim()).isTrue();
        assertThat(slot.claim()).isFalse();

        slot.exited();
        assertThat(slot.claim()).isFalse();
    }

    @Test
    void skippedBeforeClaimPreventsRunningAndReleasesTheSlot() {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        ExecutionRecord slot = tracker.register(context());

        slot.skipped();
        // The slot is terminal: a late executor invocation must not enter the execution.
        assertThat(slot.claim()).isFalse();
        // Skipping publishes the exit observation before releasing the shared tracker.
        assertThat(slot.terminal().isDone()).isTrue();
        // A second skip is a no-op; the tracker was released exactly once either way.
        slot.skipped();
        assertThat(tracker.isDone()).isTrue();
    }

    @Test
    void exitedIsIdempotentAndReleasesOnce() {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        ExecutionRecord slot = tracker.register(context());

        assertThat(slot.claim()).isTrue();
        slot.exited();
        slot.exited();
        assertThat(tracker.isDone()).isTrue();
    }

    @Test
    void skipIfPendingPublishesExitAndWinsOnlyOnce() {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        ExecutionRecord slot = tracker.register(context());

        assertThat(slot.skipIfPending()).isTrue();
        assertThat(slot.state()).isEqualTo(ExecutionState.SKIPPED);
        assertThat(slot.isOutstanding()).isFalse();
        // A skipped record can never be claimed afterwards.
        assertThat(slot.claim()).isFalse();
        assertThat(slot.terminal().isDone()).isTrue();
        assertThat(tracker.isDone()).isTrue();
        assertThat(slot.skipIfPending()).isFalse();
    }

    @Test
    void skipIfPendingDoesNotReleaseAClaimedSlot() {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        ExecutionRecord slot = tracker.register(context());

        assertThat(slot.claim()).isTrue();
        assertThat(slot.skipIfPending()).isFalse();
        assertThat(slot.state()).isEqualTo(ExecutionState.CLAIMED);
        assertThat(slot.terminal().isDone()).isFalse();
        assertThat(tracker.isDone()).isFalse();
    }

    @Test
    void terminalSignalCompletesWithTheWinningTransition() {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        ExecutionRecord slot = tracker.register(context());

        assertThat(slot.terminal().isDone()).isFalse();
        slot.claim();
        slot.exited();
        assertThat(slot.terminal().isDone()).isTrue();
    }

    @Test
    void isOutstandingTracksPendingRunningAndTerminalStates() {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        ExecutionRecord slot = tracker.register(context());

        assertThat(slot.isOutstanding()).isTrue();
        slot.claim();
        assertThat(slot.isOutstanding()).isTrue();
        slot.exited();
        assertThat(slot.isOutstanding()).isFalse();
    }

    @Test
    void stateAndOutstandingReflectEachLifecyclePhase() {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        ExecutionRecord slot = tracker.register(context());

        assertThat(slot.state()).isEqualTo(ExecutionState.UNCLAIMED);
        assertThat(slot.isOutstanding()).isTrue();
        assertThat(slot.claim()).isTrue();
        assertThat(slot.state()).isEqualTo(ExecutionState.CLAIMED);
        assertThat(slot.isOutstanding()).isTrue();
        slot.exited();
        assertThat(slot.state()).isEqualTo(ExecutionState.EXITED);
        assertThat(slot.isOutstanding()).isFalse();

        ExecutionExitTracker skippedTracker = ExecutionExitTracker.create(1);
        ExecutionRecord skipped = skippedTracker.register(context());
        skipped.skipped();
        assertThat(skipped.state()).isEqualTo(ExecutionState.SKIPPED);
        assertThat(skipped.isOutstanding()).isFalse();
    }

    @Test
    void skippedPublishesTerminalBeforeTrackerExitListenerRuns() {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        ExecutionRecord slot = tracker.register(context());

        tracker.executionExit()
                .addListener(() -> assertThat(slot.terminal().isDone()).isTrue(), MoreExecutors.directExecutor());
        slot.skipped();
    }

    @Test
    void exitedPublishesTerminalBeforeTrackerExitListenerRuns() {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        ExecutionRecord slot = tracker.register(context());
        assertThat(slot.claim()).isTrue();

        tracker.executionExit()
                .addListener(() -> assertThat(slot.terminal().isDone()).isTrue(), MoreExecutors.directExecutor());
        slot.exited();
    }

    private static MultiTaskContext context() {
        return MultiTaskContext.resolve(MultiTaskContext.resolution(
                BatchOptions.timeout("task", java.time.Duration.ofSeconds(30)).spec(), 1));
    }
}
