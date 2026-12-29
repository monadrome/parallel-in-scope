package io.github.monadrome.parallelinscope;

import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import java.lang.reflect.Field;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Pause a winning publisher on either side of the listener pass. */
final class TokenPublicationGate {
    private TokenPublicationGate() {}

    /** Pause bridge completion after the abort pass but before cancellation reaches its delegate. */
    static void beforeDelegateCancellation(CancellationToken token, Runnable pause)
            throws ReflectiveOperationException {
        Field field = CancellationToken.class.getDeclaredField("futureToken");
        field.setAccessible(true);
        SettableFuture<?> bridge = (SettableFuture<?>) com.google.common.base.Verify.verifyNotNull(field.get(token));
        bridge.addListener(pause, Runnable::run);
    }

    static void pauseAfterCommit(
            CancellationToken.State terminal,
            CancellationToken token,
            CountDownLatch committed,
            CountDownLatch release,
            CompletableFuture<Boolean> resumed) {
        try {
            Field field = CancellationToken.class.getDeclaredField("requestCancellationLink");
            field.setAccessible(true);
            CancellationToken.RequestCancellationLink original =
                    (CancellationToken.RequestCancellationLink) field.get(token);
            var link = spy(original == null ? token.cancelOn(SettableFuture.create()) : original);
            var paused = new AtomicBoolean();
            // Publication detaches the request before any listener or propagation. Recovery
            // can still detach the original request independently while its publisher is paused.
            doAnswer(call -> {
                        if (token.state() == terminal && paused.compareAndSet(false, true)) {
                            committed.countDown();
                            resumed.complete(Uninterruptibles.awaitUninterruptibly(release, 10, TimeUnit.SECONDS));
                        }
                        return call.callRealMethod();
                    })
                    .when(link)
                    .sever();
            field.set(token, link);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }
}
