package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Diagnostic delivery is best effort: no failure in starting or running a delivery reaches the caller. */
class AnnouncementsTest {

    @Test
    void aMessageRunsOnTheGivenExecutor() {
        AtomicInteger runs = new AtomicInteger();

        new Announcements(Runnable::run).deliver(runs::incrementAndGet);

        assertThat(runs).hasValue(1);
    }

    /** Thread construction can run application code synchronously on the interrupted caller. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void startingADiagnosticWorkerPreservesTheCallersInterrupt(boolean fail) {
        AtomicBoolean consumed = new AtomicBoolean();
        InheritableThreadLocal<String> local = new InheritableThreadLocal<String>() {
            @Override
            protected String childValue(String parent) {
                consumed.set(Thread.interrupted());
                if (fail) {
                    throw new SecurityException("cannot create worker");
                }
                return parent;
            }
        };
        Announcements delivery =
                new Announcements(command -> Executors.defaultThreadFactory().newThread(command));
        local.set("inherited");
        try {
            Thread.currentThread().interrupt();
            delivery.deliver(() -> {});
            boolean restored = Thread.interrupted();
            assertThat(consumed).isTrue();
            assertThat(restored).isTrue();
        } finally {
            Thread.interrupted();
            local.remove();
        }
    }

    @Test
    void anInterruptedSubmissionRestoresTheFlagWithoutThrowing() {
        try {
            new Announcements(command -> PreparedStates.throwUnchecked(new InterruptedException())).deliver(() -> {});
            assertThat(Thread.interrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void aFailingHandlerIsDropped() {
        new Announcements(Runnable::run).deliver(() -> {
            throw new IllegalStateException("handler failure");
        });
    }

    @Test
    void aRejectedOrFailedDeliveryIsDropped() {
        AtomicInteger runs = new AtomicInteger();

        new Announcements(command -> {
                    throw new RejectedExecutionException("services shut down");
                })
                .deliver(runs::incrementAndGet);
        new Announcements(command -> {
                    throw new SecurityException("thread creation denied");
                })
                .deliver(runs::incrementAndGet);

        assertThat(runs).hasValue(0);
    }

    /**
     * Creating the delivery thread can fail with an {@link OutOfMemoryError} on the admitting thread,
     * and a handler can fail with an {@link Error}; neither reaches the caller. Each delivery runs
     * inside {@code assertThatCode}, so an error that escapes fails this test instead of the test JVM.
     */
    @Test
    void anErrorStartingOrRunningADeliveryIsDropped() {
        assertThatCode(() -> new Announcements(command -> {
                            throw new OutOfMemoryError("unable to create native thread");
                        })
                        .deliver(() -> {}))
                .doesNotThrowAnyException();
        assertThatCode(() -> new Announcements(Runnable::run).deliver(() -> {
                    throw new AssertionError("handler error");
                }))
                .doesNotThrowAnyException();
    }
}
