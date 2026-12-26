package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Deterministic cover for the admission/close race (registry claim
 * {@code runtime-admission-vs-close}): the entire startup is one admission, so a close that races
 * it cannot retire the framework services — including the deadline scheduler — while the admission
 * is still setting up. The test holds one admission open across {@code close()} and asserts
 * quiescence stays unreached until the admission exits; dropping the {@code activeAdmissions}
 * check in {@code shutdownServicesWhenAdmissionsComplete} retires the services under the
 * in-flight admission and fails the first assertion.
 */
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ParRuntimeAdmissionRaceTest {

    @Test
    void closeWithAnAdmissionInFlightDoesNotRetireServicesUntilTheAdmissionExits() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        ExecutorService admissionThread = Executors.newSingleThreadExecutor();
        ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("io"), pool)
                .defaultPar(ParId.of("io"))
                .build();
        CountDownLatch admissionEntered = new CountDownLatch(1);
        CountDownLatch releaseAdmission = new CountDownLatch(1);
        try {
            Future<?> admission = admissionThread.submit(() -> runtime.whileOpen(() -> {
                admissionEntered.countDown();
                await(releaseAdmission);
                return null;
            }));
            assertThat(admissionEntered.await(5, TimeUnit.SECONDS))
                    .as("the admission is in flight")
                    .isTrue();
            assertThat(runtime.closed()).isFalse();
            assertThat(runtime.inFlight())
                    .as("the open admission counts as in-flight work")
                    .isOne();

            runtime.close();

            assertThat(runtime.awaitQuiescence(Duration.ofMillis(100)))
                    .as("an in-flight admission pins the framework services across close()")
                    .isFalse();

            releaseAdmission.countDown();
            admission.get(5, TimeUnit.SECONDS);

            assertThat(runtime.awaitQuiescence(Duration.ofSeconds(5)))
                    .as("the last admission's exit lets close() retire the services")
                    .isTrue();
            assertThat(runtime.inFlight()).isZero();
        } finally {
            releaseAdmission.countDown();
            admissionThread.shutdownNow();
            pool.shutdownNow();
        }
    }

    @Test
    void closeBetweenTheTwoAdmissionChecksRollsBackTheReservation() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (ParRuntime runtime =
                ParRuntime.builder().register(ParId.of("io"), pool).build()) {
            // No application callback separates the two reads of closed. Pause at the real increment.
            Field field = ParRuntime.class.getDeclaredField("activeAdmissions");
            field.setAccessible(true);
            AtomicInteger admissions = spy((AtomicInteger) field.get(runtime));
            field.set(runtime, admissions);
            doAnswer(call -> {
                        int reserved = (int) call.callRealMethod();
                        runtime.close();
                        return reserved;
                    })
                    .when(admissions)
                    .incrementAndGet();

            assertThatThrownBy(() -> runtime.whileOpen(() -> {
                        throw new AssertionError("closed runtime admitted work");
                    }))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("closed");
            assertThat(runtime.inFlight()).isZero();
            assertThat(runtime.awaitQuiescence(Duration.ofSeconds(5))).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }
}
