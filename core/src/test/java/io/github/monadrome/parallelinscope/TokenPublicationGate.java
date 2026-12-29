package io.github.monadrome.parallelinscope;

import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.google.common.util.concurrent.Uninterruptibles;
import java.lang.reflect.Field;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Suspend a winning publisher before it can visit any children or invoke any listener. */
final class TokenPublicationGate {
    private TokenPublicationGate() {}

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
            var link = spy(
                    original == null
                            ? token.cancelOn(com.google.common.util.concurrent.SettableFuture.create())
                            : original);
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
