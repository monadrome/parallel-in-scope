package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;

import com.google.common.util.concurrent.SettableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jetbrains.lincheck.Lincheck;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Lincheck exploration of the cancellation races that the repeated stress tests sample.
 *
 * <p>Each invocation builds a fresh token graph, starts the contending threads, and asserts the
 * invariant that must hold in every interleaving: the winning transition is exactly one terminal
 * state, bound work is cancelled either by the winning transition or by the bind callback, and a
 * state listener observes the terminal transition exactly once.
 *
 * <p>The request-link race runs under the relaxed Java Memory Model: its two sides each publish one
 * field and then read the other side's, which only {@code volatile} keeps from both reading stale
 * values.
 */
@SuppressWarnings("FutureReturnValueIgnored")
@Timeout(120)
public class CancellationTokenLincheckTest {

    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor();

    @AfterAll
    static void shutdownTimer() {
        TIMER.shutdownNow();
    }

    @Test
    void cancelRacingBindAlwaysCancelsBoundWork() {
        Lincheck.runConcurrentTest(LincheckModels.INVOCATIONS, LincheckModels.sequentialConsistency(), () -> {
            CancellationToken token = CancellationToken.create();
            SettableFuture<Void> submission = SettableFuture.create();
            AtomicInteger notifications = new AtomicInteger();
            AtomicReference<SettableFuture<String>> bound = new AtomicReference<>();
            token.addStateListener(state -> notifications.incrementAndGet());

            Thread canceller = new Thread(() -> token.cancel());
            Thread binder = new Thread(() -> bound.set(PreparedStates.bindSingleton(token, submission, TIMER)));
            canceller.start();
            binder.start();
            join(canceller);
            join(binder);

            assertState("task", verifyNotNull(bound.get()).isCancelled());
            assertState("submission", submission.isCancelled());
            assertState("token state " + token.state(), token.state() == CancellationToken.State.CANCELLED);
            assertState("listener notifications " + notifications.get(), notifications.get() == 1);
        });
    }

    @Test
    void awaitAllCannotLoseSubmissionWhenCancellationMissesTheBinding() {
        Lincheck.runConcurrentTest(LincheckModels.INVOCATIONS, LincheckModels.sequentialConsistency(), () -> {
            CancellationToken token = CancellationToken.create();
            // Model the two independent cancellation targets without an executor or a timer.
            // Await-all cancels the member outcome through the bridge. Only the work handle
            // can release a pending submission when the cancelling thread saw no binding.
            SettableFuture<Void> business = SettableFuture.create();
            SettableFuture<Void> work = SettableFuture.create();
            Thread canceller = new Thread(() -> token.cancel());
            Thread binder = new Thread(() -> token.bindOutcome(work, TIMER, commit -> business));

            canceller.start();
            binder.start();
            join(canceller);
            join(binder);

            assertState("business", business.isCancelled());
            assertState("bound work", work.isCancelled());
        });
    }

    @Test
    void parentCancelRacingChildBindAlwaysCancelsChildWork() {
        Lincheck.runConcurrentTest(LincheckModels.INVOCATIONS, LincheckModels.sequentialConsistency(), () -> {
            PreparedStates.TokenPair tokens = PreparedStates.parentChild();
            CancellationToken parent = tokens.parent();
            CancellationToken child = tokens.child();
            SettableFuture<Void> submission = SettableFuture.create();
            AtomicInteger notifications = new AtomicInteger();
            AtomicReference<SettableFuture<String>> bound = new AtomicReference<>();
            child.addStateListener(state -> notifications.incrementAndGet());

            Thread canceller = new Thread(() -> parent.cancel());
            Thread binder = new Thread(() -> bound.set(PreparedStates.bindSingleton(child, submission, TIMER)));
            canceller.start();
            binder.start();
            join(canceller);
            join(binder);

            assertState("parent state " + parent.state(), parent.state() == CancellationToken.State.CANCELLED);
            assertState("child state " + child.state(), child.state() == CancellationToken.State.PROPAGATED_CANCELLED);
            assertState("task", verifyNotNull(bound.get()).isCancelled());
            assertState("submission", submission.isCancelled());
            assertState("child listener notifications " + notifications.get(), notifications.get() == 1);
        });
    }

    /*
     * cancelOn publishes its link and then reads the state; the commit CASes the state and then reads
     * the link. Without a happens-before edge between the link write and the commit's read, both
     * sides can miss each other, and the link survives the commit. A later signal then reports the
     * token as cancelled by its caller although the explicit cancel() won.
     */
    @Test
    void cancelOnRacingCommitAlwaysSeversTheLink() {
        Lincheck.runConcurrentTest(LincheckModels.INVOCATIONS, LincheckModels.relaxedJava(), () -> {
            CancellationToken token = CancellationToken.create();
            SettableFuture<Void> signal = SettableFuture.create();
            AtomicReference<CancellationToken.RequestCancellationLink> link = new AtomicReference<>();

            Thread linker = new Thread(() -> link.set(token.cancelOn(signal)));
            Thread canceller = new Thread(() -> token.cancel());
            linker.start();
            canceller.start();
            join(linker);
            join(canceller);
            signal.set(null);

            verifyNotNull(link.get());
            assertState("token state " + token.state(), token.state() == CancellationToken.State.CANCELLED);
            assertState("cancelled by caller after a losing request link", !token.cancelledByCaller());
        });
    }

    private static void join(Thread thread) {
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }

    private static void assertState(String invariant, boolean holds) {
        if (!holds) {
            throw new AssertionError(invariant);
        }
    }
}
