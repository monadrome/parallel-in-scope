package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ParRuntimeTest {
    @Test
    void propagatesAndRestoresTransmittableThreadLocalForEveryTask() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        TransmittableThreadLocal<String> context = new TransmittableThreadLocal<>();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            executor.submit(() -> {}).get(2, TimeUnit.SECONDS);
            context.set("request-42");

            TaskBatch<String> result = global.par(ParId.of("worker"))
                    .submitBatch(
                            Arrays.asList(1, 2),
                            ignored -> context.get(),
                            BatchOptions.timeout("ttl", Duration.ofSeconds(30)).parallelism(1));

            assertThat(result.results())
                    .extracting(future -> future.get(2, TimeUnit.SECONDS))
                    .containsExactly("request-42", "request-42");

            AtomicReference<String> workerAfterTasks = new AtomicReference<>();
            executor.submit(() -> workerAfterTasks.set(context.get())).get(2, TimeUnit.SECONDS);
            assertThat(workerAfterTasks.get()).isNull();
        } finally {
            context.remove();
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void executorRuntimeIsPackagePrivateImplementationDetail() {
        assertThat(Modifier.isPublic(ExecutorRuntime.class.getModifiers())).isFalse();
    }

    @Test
    void buildsImmutableNamedEntriesAndSharesRuntimeBySuppliedIdentity() {
        ExecutorService executor = Executors.newFixedThreadPool(1);
        try {
            ParRuntime global = ParRuntime.builder()
                    .register(ParId.of("one"), executor)
                    .register(ParId.of("same"), executor)
                    .defaultPar(ParId.of("one"))
                    .build();

            assertThat(global.defaultPar()).isSameAs(global.par(ParId.of("one")));
            assertThat(global.par(ParId.of("one")).id()).isEqualTo(ParId.of("one"));
            assertThat(global.par(ParId.of("one")).runtime()).isSameAs(global);
            assertThat(global.par(ParId.of("one")).runtime())
                    .isSameAs(global.par(ParId.of("same")).runtime());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void rejectsUnknownDefaultAndDuplicateNames() {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            assertThatThrownBy(() ->
                            ParRuntime.builder().defaultPar(ParId.of("missing")).build())
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ParRuntime.builder()
                            .register(ParId.of("x"), executor)
                            .register(ParId.of("x"), executor))
                    .isInstanceOf(IllegalArgumentException.class);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void executesUsingTheExecutorBoundAtBuildTime() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            ParRuntime global =
                    ParRuntime.builder().register(ParId.of("io"), executor).build();

            TaskBatch<Integer> result = global.par(ParId.of("io"))
                    .submitBatch(
                            Collections.singletonList(2),
                            value -> value + 1,
                            BatchOptions.timeout("increment", Duration.ofSeconds(30)));

            assertThat(result.results().get(0).get()).isEqualTo(3);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void topLevelBatchWithInheritedTimeoutIsRejectedWithoutAnEnclosingTask() {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            ParRuntime global =
                    ParRuntime.builder().register(ParId.of("io"), executor).build();
            try {
                assertThatThrownBy(() -> global.par(ParId.of("io"))
                                .submitBatch(
                                        Collections.singletonList(1),
                                        value -> value + 1,
                                        BatchOptions.inheritTimeout("orphan")))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("no enclosing deadline to inherit");
            } finally {
                global.close();
            }
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * Pre-admission validation stays synchronous even when the batch executor is broken at
     * handoff: the missing-deadline failure is a caller-contract violation detected before any
     * submission, so it throws directly instead of surfacing as an element submission failure.
     */
    @Test
    void batchPreAdmissionValidationStaysSynchronousWithBrokenHandoffExecutor() {
        ExecutorService broken = new AbstractExecutorService() {
            private volatile boolean shutdown;

            @Override
            public void shutdown() {
                shutdown = true;
            }

            @Override
            public List<Runnable> shutdownNow() {
                shutdown = true;
                return Collections.emptyList();
            }

            @Override
            public boolean isShutdown() {
                return shutdown;
            }

            @Override
            public boolean isTerminated() {
                return shutdown;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return shutdown;
            }

            @Override
            public void execute(Runnable command) {
                throw new AssertionError("handoff broken");
            }
        };
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("broken"), broken).build();
        try {
            assertThatThrownBy(() -> global.par(ParId.of("broken"))
                            .submitBatch(
                                    Collections.singletonList(1),
                                    value -> value + 1,
                                    BatchOptions.inheritTimeout("orphan")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("no enclosing deadline to inherit");
        } finally {
            global.close();
            broken.shutdownNow();
        }
    }

    @Test
    void nullAndEmptyInputsProduceUsableEmptyBatchResults() {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            ParRuntime global =
                    ParRuntime.builder().register(ParId.of("io"), executor).build();

            assertThat(global.par(ParId.of("io"))
                            .submitBatch(null, value -> value, BatchOptions.timeout("empty", Duration.ofSeconds(30)))
                            .results())
                    .isEmpty();
            assertThat(global.par(ParId.of("io"))
                            .submitBatch(
                                    Collections.<Integer>emptyList(),
                                    value -> value,
                                    BatchOptions.timeout("empty", Duration.ofSeconds(30)))
                            .results())
                    .isEmpty();
            global.close();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void nestedSlidingWindowsDoNotSerializeTheirSubmitterLoops() throws Exception {
        ExecutorService outerExecutor = Executors.newSingleThreadExecutor();
        ExecutorService innerExecutor = Executors.newSingleThreadExecutor();
        ParRuntime global = ParRuntime.builder()
                .register(ParId.of("outer"), outerExecutor)
                .register(ParId.of("inner"), innerExecutor)
                .build();
        try {
            TaskBatch<Integer> outer = global.par(ParId.of("outer"))
                    .submitBatch(
                            Arrays.asList(1, 99),
                            ignored -> {
                                TaskBatch<Integer> inner = global.par(ParId.of("inner"))
                                        .submitBatch(
                                                Arrays.asList(1, 2),
                                                value -> value + 1,
                                                BatchOptions.timeout("inner", Duration.ofSeconds(30))
                                                        .parallelism(1));
                                try {
                                    return inner.results().get(1).get(2, TimeUnit.SECONDS);
                                } catch (Exception failure) {
                                    throw new RuntimeException(failure);
                                }
                            },
                            BatchOptions.timeout("outer", Duration.ofSeconds(30))
                                    .parallelism(1));

            assertThat(outer.results().get(0).get(3, TimeUnit.SECONDS)).isEqualTo(3);
        } finally {
            global.close();
            outerExecutor.shutdownNow();
            innerExecutor.shutdownNow();
        }
    }

    @Test
    void closeFromDirectExecutorTaskDoesNotDeadlockBatchAdmission() throws Exception {
        ExecutorService directExecutor = MoreExecutors.newDirectExecutorService();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("cpu"), directExecutor).build();
        try {
            TaskBatch<Integer> result = global.par(ParId.of("cpu"))
                    .submitBatch(
                            Collections.singletonList(1),
                            value -> {
                                global.close();
                                return value + 1;
                            },
                            BatchOptions.timeout("cpu", Duration.ofSeconds(30)));

            assertThat(result.results().get(0).get(2, TimeUnit.SECONDS)).isEqualTo(2);
            assertThat(global.closed()).isTrue();
        } finally {
            global.close();
            directExecutor.shutdownNow();
        }
    }

    @SuppressWarnings("NullAway")
    @Test
    void rejectsBlankParIdsAndNullExecutors() {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            ParRuntime.Builder builder = ParRuntime.builder().register(ParId.of("io"), executor);
            assertThat(builder).isNotNull();
            assertThatThrownBy(() -> ParRuntime.builder().register(ParId.of(""), executor))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ParRuntime.builder().register(ParId.of("null"), null))
                    .isInstanceOf(NullPointerException.class);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void awaitQuiescenceWaitsForCloseAndDrain() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("io"), executor).build();
        try {
            assertThat(global.awaitQuiescence(Duration.ofMillis(20))).isFalse();

            TaskBatch<String> batch = global.par(ParId.of("io"))
                    .submitBatch(
                            Arrays.asList("a", "b"), x -> x, BatchOptions.timeout("quiesce", Duration.ofSeconds(30)));
            batch.valuesOrThrow();
            global.close();

            assertThat(global.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
            assertThat(global.inFlight()).isZero();
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void awaitQuiescenceSaturatesAstronomicTimeouts() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            global.close();

            // Duration.ofSeconds(Long.MAX_VALUE) overflows toNanos(); the wait must saturate and
            // report quiescence immediately instead of throwing ArithmeticException.
            long start = System.nanoTime();
            assertThat(global.awaitQuiescence(Duration.ofSeconds(Long.MAX_VALUE)))
                    .isTrue();
            assertThat(System.nanoTime() - start).isLessThan(TimeUnit.SECONDS.toNanos(5));
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void awaitQuiescenceTreatsNegativeOverflowAsAnElapsedBudget() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            // Duration.ofSeconds(-10_000_000_000L) overflows toNanos() in the negative direction.
            // On this not-yet-quiescent runtime an elapsed budget must report false immediately,
            // not park on the ~292-year wait the old conversion produced. The wait runs on its
            // own thread so a regression surfaces as a failure after a bounded watchdog wait;
            // the interrupt then propagates as the method's declared InterruptedException.
            AtomicBoolean result = new AtomicBoolean();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread waiter = new Thread(() -> {
                try {
                    result.set(global.awaitQuiescence(Duration.ofSeconds(-10_000_000_000L)));
                } catch (Throwable t) {
                    failure.set(t);
                }
            });
            waiter.start();
            try {
                waiter.join(2000L);
                assertThat(waiter.isAlive())
                        .as("awaitQuiescence returned instead of parking on the saturated wait")
                        .isFalse();
            } finally {
                waiter.interrupt();
                waiter.join(2000L);
            }
            assertThat(failure.get()).isNull();
            assertThat(result.get()).isFalse();

            // An in-range negative budget already read as elapsed; keep it pinned.
            assertThat(global.awaitQuiescence(Duration.ofMillis(-5))).isFalse();

            global.close();
            assertThat(global.awaitQuiescence(Duration.ofSeconds(-10_000_000_000L)))
                    .isTrue();
            assertThat(global.awaitQuiescence(Duration.ofMillis(-5))).isTrue();
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void awaitQuiescenceWaitsForTaskExecutionsThatOutliveTheirCancelledFutures() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("io"), executor).build();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            TaskBatch<String> batch = global.par(ParId.of("io"))
                    .submitBatch(
                            Collections.singletonList("a"),
                            x -> {
                                entered.countDown();
                                // Ignore interruption: the future is cancelled immediately, but
                                // the execution stays inside user code until released.
                                boolean interrupted = false;
                                while (true) {
                                    try {
                                        release.await();
                                        break;
                                    } catch (InterruptedException ignored) {
                                        interrupted = true;
                                    }
                                }
                                if (interrupted) Thread.currentThread().interrupt();
                                return x;
                            },
                            BatchOptions.timeout("execution-quiesce", Duration.ofSeconds(30)));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();

            batch.results().get(0).cancel(true);
            assertThat(batch.results().get(0).isDone()).isTrue();
            global.close();

            // Services have drained and the future is terminal, but the execution is still running:
            // quiescence must not be reported.
            assertThat(global.awaitQuiescence(Duration.ofMillis(200))).isFalse();

            release.countDown();
            assertThat(global.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
        } finally {
            release.countDown();
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void awaitQuiescenceCoversSingleSubmittedTaskExecutions() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("io"), executor).build();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            TaskFuture<String> task = global.par(ParId.of("io"))
                    .submit(
                            "parked",
                            () -> {
                                entered.countDown();
                                boolean interrupted = false;
                                while (true) {
                                    try {
                                        release.await();
                                        break;
                                    } catch (InterruptedException ignored) {
                                        interrupted = true;
                                    }
                                }
                                if (interrupted) Thread.currentThread().interrupt();
                                return "done";
                            },
                            TaskOptions.timeout(Duration.ofSeconds(30)));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();

            task.cancel(true);
            global.close();

            assertThat(global.awaitQuiescence(Duration.ofMillis(200))).isFalse();

            release.countDown();
            assertThat(global.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
        } finally {
            release.countDown();
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void awaitQuiescenceThrowsBeforeAnsweringStateWhenTheCallerIsInterrupted() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("io"), executor).build();
        try {
            global.close();
            assertThat(global.awaitQuiescence(Duration.ofSeconds(2))).isTrue();

            // The interrupt check runs before the state check: an already-quiescent runtime must
            // not convert a pre-interrupted caller into a true return value.
            Thread.currentThread().interrupt();
            try {
                assertThatThrownBy(() -> global.awaitQuiescence(Duration.ZERO))
                        .isInstanceOf(InterruptedException.class);
                assertThat(Thread.currentThread().isInterrupted()).isFalse();
            } finally {
                Thread.interrupted();
            }
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void successfulAwaitQuiescenceReleasesTheMonitorForLaterCallers() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            global.close();
            assertThat(global.awaitQuiescence(Duration.ofSeconds(2))).isTrue();

            // A successful timed wait must not retain the quiescence monitor. The probe runs on
            // another thread because a ReentrantLock is reentrant: this thread could re-enter its
            // own leaked hold and hide it.
            AtomicBoolean result = new AtomicBoolean();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread caller = new Thread(() -> {
                try {
                    result.set(global.awaitQuiescence(Duration.ZERO));
                } catch (Throwable t) {
                    failure.set(t);
                }
            });
            // Daemon: if a future regression reintroduces the leak, the probe stays blocked in
            // enter() forever and must not pin the test JVM.
            caller.setDaemon(true);
            caller.start();
            caller.join(2000L);
            assertThat(caller.isAlive())
                    .as("a later caller hung: the successful wait never released the monitor")
                    .isFalse();
            assertThat(failure.get()).isNull();
            assertThat(result.get()).isTrue();
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void quiescenceRetiresTheTimeoutActionThreads() throws Exception {
        // Quiescence includes the framework services having shut down: a thread that ran a timeout
        // action exits with its pool instead of idling out the pool's keep-alive after the runtime
        // reports quiescent, and the pool then refuses new actions.
        ParRuntime global = ParRuntime.builder().build();
        AtomicReference<Thread> actionThread = new AtomicReference<>();
        CountDownLatch ran = new CountDownLatch(1);
        try {
            global.releases().execute(() -> {
                actionThread.set(Thread.currentThread());
                ran.countDown();
            });
            assertThat(ran.await(5, TimeUnit.SECONDS)).isTrue();

            global.close();
            assertThat(global.awaitQuiescence(Duration.ofSeconds(5))).isTrue();

            Thread thread = Objects.requireNonNull(actionThread.get());
            thread.join(TimeUnit.SECONDS.toMillis(5));
            assertThat(thread.isAlive())
                    .as("the timeout-action thread outlived quiescence")
                    .isFalse();
            assertThatThrownBy(() -> global.releases().execute(() -> {}))
                    .isInstanceOf(RejectedExecutionException.class);
        } finally {
            global.close();
        }
    }

    @Test
    void awaitQuiescencePropagatesInterruptionWhileWaiting() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            AtomicReference<Throwable> failure = new AtomicReference<>();
            AtomicBoolean flagCleared = new AtomicBoolean();
            Thread waiter = new Thread(() -> {
                try {
                    global.awaitQuiescence(Duration.ofSeconds(30));
                } catch (InterruptedException e) {
                    failure.set(e);
                    flagCleared.set(!Thread.currentThread().isInterrupted());
                }
            });
            waiter.start();
            // No "parked" signal exists on this path; the grace period makes it overwhelmingly
            // likely the interrupt lands mid-wait rather than in the pre-check. Either way the
            // contract is the same InterruptedException, asserted below.
            Thread.sleep(200);
            waiter.interrupt();
            waiter.join(2000L);
            assertThat(waiter.isAlive()).as("an interrupted wait did not exit").isFalse();
            assertThat(failure.get()).isInstanceOf(InterruptedException.class);
            assertThat(flagCleared.get()).isTrue();
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void awaitQuiescenceWakesPromptlyWhenTheLastTrackedExecutionExits() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("io"), executor).build();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            TaskFuture<String> task = global.par(ParId.of("io"))
                    .submit(
                            "parked",
                            () -> {
                                entered.countDown();
                                boolean interrupted = false;
                                while (true) {
                                    try {
                                        release.await();
                                        break;
                                    } catch (InterruptedException ignored) {
                                        interrupted = true;
                                    }
                                }
                                if (interrupted) Thread.currentThread().interrupt();
                                return "done";
                            },
                            TaskOptions.timeout(Duration.ofSeconds(30)));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();

            task.cancel(true);
            global.close();

            // Park the waiter while the execution is still running: the execution-exit listener's signal
            // is then the only thing that can end the wait before the budget expires. No "parked"
            // signal exists on this path; the grace period parks the waiter before the release.
            AtomicBoolean result = new AtomicBoolean();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread waiter = new Thread(() -> {
                try {
                    result.set(global.awaitQuiescence(Duration.ofSeconds(30)));
                } catch (Throwable t) {
                    failure.set(t);
                }
            });
            waiter.setDaemon(true);
            waiter.start();
            Thread.sleep(200);
            release.countDown();
            waiter.join(5000L);
            assertThat(waiter.isAlive())
                    .as("execution exit never woke the parked waiter")
                    .isFalse();
            assertThat(failure.get()).isNull();
            assertThat(result.get()).isTrue();
        } finally {
            release.countDown();
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void rejectsNewBatchesAfterCloseWithoutClosingBorrowedExecutor() {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("io"), executor).build();
        try {
            global.close();

            assertThat(global.closed()).isTrue();
            assertThat(executor.isShutdown()).isFalse();
            assertThatThrownBy(() -> global.par(ParId.of("io"))
                            .submitBatch(
                                    Collections.singletonList(1),
                                    value -> value + 1,
                                    BatchOptions.timeout("closed", Duration.ofSeconds(30))))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("ParRuntime is closed");
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void closeRejectsNewWorkWhileAnAdmittedBatchCompletesSetup() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ExecutorService callers = Executors.newFixedThreadPool(2);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("io"), executor).build();
        CountDownLatch setupEntered = new CountDownLatch(1);
        CountDownLatch releaseSetup = new CountDownLatch(1);
        CountDownLatch closeReturned = new CountDownLatch(1);
        try {
            Future<?> setup = callers.submit(() -> global.whileOpen(() -> {
                setupEntered.countDown();
                awaitLatch(releaseSetup);
                return null;
            }));
            assertThat(setupEntered.await(5, TimeUnit.SECONDS)).isTrue();

            Future<?> close = callers.submit(() -> {
                global.close();
                closeReturned.countDown();
            });
            assertThat(closeReturned.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(global.closed()).isTrue();

            releaseSetup.countDown();
            setup.get(5, TimeUnit.SECONDS);
            close.get(5, TimeUnit.SECONDS);
            assertThat(global.closed()).isTrue();
            assertThatThrownBy(() -> global.par(ParId.of("io"))
                            .submitBatch(
                                    Collections.singletonList(1),
                                    value -> value + 1,
                                    BatchOptions.timeout("closed", Duration.ofSeconds(30))))
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            releaseSetup.countDown();
            global.close();
            callers.shutdownNow();
            executor.shutdownNow();
        }
    }

    @Test
    void closeLetsAnAdmittedBatchDrainWithoutClosingItsBorrowedExecutor() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("io"), executor).build();
        CountDownLatch firstTaskStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstTask = new CountDownLatch(1);
        try {
            TaskBatch<Integer> result = global.par(ParId.of("io"))
                    .submitBatch(
                            Arrays.asList(1, 2, 3),
                            value -> {
                                if (value == 1) {
                                    firstTaskStarted.countDown();
                                    awaitLatch(releaseFirstTask);
                                }
                                return value + 1;
                            },
                            BatchOptions.timeout("drain", Duration.ofSeconds(30))
                                    .parallelism(1));
            assertThat(firstTaskStarted.await(5, TimeUnit.SECONDS)).isTrue();

            global.close();
            releaseFirstTask.countDown();

            assertThat(executor.isShutdown()).isFalse();
            assertThat(result.results().get(0).get(5, TimeUnit.SECONDS)).isEqualTo(2);
            assertThat(result.results().get(1).get(5, TimeUnit.SECONDS)).isEqualTo(3);
            assertThat(result.results().get(2).get(5, TimeUnit.SECONDS)).isEqualTo(4);
        } finally {
            releaseFirstTask.countDown();
            global.close();
            executor.shutdownNow();
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("timed out waiting for test latch");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while waiting for test latch", e);
        }
    }

    @Test
    void cancelledQueueEntriesRetainCapacityUntilTheExecutorOwnerPurges() throws Exception {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new java.util.concurrent.ArrayBlockingQueue<>(1));
        ParRuntime runtime =
                ParRuntime.builder().register(ParId.of("io"), executor).build();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            TaskBatch<Integer> batch = runtime.par(ParId.of("io"))
                    .submitBatch(
                            Arrays.asList(0, 1),
                            value -> {
                                if (value == 0) {
                                    entered.countDown();
                                    com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly(release);
                                }
                                return value;
                            },
                            BatchOptions.timeout("retained", Duration.ofSeconds(30))
                                    .parallelism(2));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            ExecutionPhaseHintFuture<?> queued =
                    (ExecutionPhaseHintFuture<?>) executor.getQueue().element();
            assertThat(batch.results().get(1).cancel(false)).isTrue();
            assertThat(queued.phase()).isEqualTo(ExecutionPhase.CANCELLED_BEFORE_RUN);
            assertThat(queued.callableReleased()).isTrue();
            assertThat(executor.getQueue()).containsExactly(queued);
            assertThatThrownBy(() -> executor.execute(() -> {})).isInstanceOf(RejectedExecutionException.class);
            executor.purge();
            assertThat(executor.getQueue()).isEmpty();
        } finally {
            release.countDown();
            runtime.close();
            executor.shutdownNow();
        }
    }

    @Test
    @SuppressWarnings("DoNotCall") // asserts the runtime guard behind the immutable type
    void exposesImmutableTopology() {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            ParRuntime global =
                    ParRuntime.builder().register(ParId.of("one"), executor).build();

            assertThat(global.executorDependencyReport().cyclicComponents()).isEmpty();
            assertThat(global.find(ParId.of("one"))).contains(global.par(ParId.of("one")));
            assertThat(global.find(ParId.of("missing"))).isEmpty();
            assertThat(global.pars()).containsOnlyKeys(ParId.of("one"));
            Par entry = global.par(ParId.of("one"));
            assertThat(global.pars().get(ParId.of("one"))).isSameAs(entry);
            assertThat(entry.executorRuntime().submissionExecutor()).isSameAs(executor);
            assertThatThrownBy(() -> global.pars().clear()).isInstanceOf(UnsupportedOperationException.class);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("Submission uses the registered plain, scheduled, or listening executor directly")
    void executorRuntimeKeepsSuppliedIdentityAndCreatesOnlyNeededAdapter() {
        ExecutorService plain = Executors.newSingleThreadExecutor();
        ExecutorService scheduled = Executors.newSingleThreadScheduledExecutor();
        ListeningExecutorService listening = MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor());
        try {
            ExecutorRuntime plainRuntime = new ExecutorRuntime(plain);
            ExecutorRuntime listeningRuntime = new ExecutorRuntime(listening);
            ExecutorIdentity samePlain = new ExecutorIdentity(plain);
            ExecutorIdentity different = new ExecutorIdentity(listening);

            assertThat(plainRuntime.submissionExecutor()).isSameAs(plain);
            assertThat(new ExecutorRuntime(scheduled).submissionExecutor()).isSameAs(scheduled);
            assertThat(listeningRuntime.submissionExecutor()).isSameAs(listening);
            assertThat(listeningRuntime.identity().suppliedExecutor()).isSameAs(listening);
            assertThat(plainRuntime.identity()).isEqualTo(samePlain).isNotEqualTo(different);
            assertThat(plainRuntime.identity().hashCode()).isEqualTo(samePlain.hashCode());
            assertThat(plainRuntime.identity().suppliedExecutor()).isSameAs(plain);
            assertThat(plainRuntime.identity().toString()).contains("@");
        } finally {
            plain.shutdownNow();
            scheduled.shutdownNow();
            listening.shutdownNow();
        }
    }

    @Test
    void batchReportAttributesDeadlineCancellationAsTimeout() {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("io"), executor).build();
        try {
            TaskBatch<Integer> result = global.par(ParId.of("io"))
                    .submitBatch(
                            Arrays.asList(1, 2),
                            ignored -> {
                                try {
                                    Thread.sleep(10_000);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                return ignored;
                            },
                            BatchOptions.timeout("timeout-batch", Duration.ofMillis(100)));

            for (Future<Integer> future : result.results()) {
                assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS)).isInstanceOf(CancellationException.class);
            }
            // The token commits TIMEOUT before cancelling the element futures, so once every
            // future is cancelled the attribution is already stable.
            assertThat(result.report().terminationCounts())
                    .containsOnlyKeys(TaskTermination.Kind.CANCELLED)
                    .containsEntry(TaskTermination.Kind.CANCELLED, 2);
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void executorAliasValuesPreserveWhitespaceAndCase() {
        ParId alias = ParId.of(" Orders ");
        assertThat(alias.value()).isEqualTo(" Orders ");
        assertThat(alias).isNotEqualTo(ParId.of("Orders")).isNotEqualTo(ParId.of(" orders "));
        assertThat(alias).hasSameHashCodeAs(ParId.of(" Orders "));
    }

    @Test
    void aFreshRuntimeReportsAnEmptyNonNullExecutorDependencyReport() {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime runtime =
                ParRuntime.builder().register(ParId.of("io"), executor).build();
        try {
            ExecutorDependencyReport report = runtime.executorDependencyReport();
            assertThat(report).isNotNull();
            assertThat(report.cyclicComponents()).isEmpty();
            assertThat(report.dependencies()).isEmpty();
            assertThat(report).hasToString("ExecutorDependencyReport[dependencies=0, cyclicComponents=0]");
        } finally {
            runtime.close();
            executor.shutdownNow();
        }
    }

    @Test
    void closingTheClockOwnerStillDispatchesAnAcceptedChildAlarmOffTheTimer() throws Exception {
        var releaseTimer = new CountDownLatch(1);
        var timerThread = new CompletableFuture<Thread>();
        var actionThread = new CompletableFuture<Thread>();
        try (var owner = ParRuntime.builder().build()) {
            var scheduler = owner.timeoutScheduler();
            var timer = PreparedStates.startedDeadlineTimer(owner);
            var occupied = timer.submit(() -> {
                timerThread.complete(Thread.currentThread());
                return releaseTimer.await(10, TimeUnit.SECONDS);
            });
            // A different runtime can still owe work on this clock after the owner drains.
            var detector = timerThread.get(5, TimeUnit.SECONDS);
            var accepted = scheduler.schedule(
                    () -> {
                        actionThread.complete(Thread.currentThread());
                    },
                    0,
                    TimeUnit.NANOSECONDS);
            owner.close();
            assertThat(scheduler.isShutdown()).isTrue();
            assertThatThrownBy(() -> scheduler.schedule(() -> {}, 0, TimeUnit.NANOSECONDS))
                    .isInstanceOf(RejectedExecutionException.class);
            releaseTimer.countDown();
            assertThat(occupied.get(5, TimeUnit.SECONDS)).isTrue();
            accepted.get(5, TimeUnit.SECONDS);
            assertThat(actionThread.get(5, TimeUnit.SECONDS)).isNotSameAs(detector);
            assertThat(scheduler.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            releaseTimer.countDown();
        }
    }

    @Test
    void dispatchingSchedulerAwaitTerminationIsFalseWhileATimerEntryIsPending() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime runtime =
                ParRuntime.builder().register(ParId.of("io"), executor).build();
        try {
            java.util.concurrent.ScheduledExecutorService scheduler = runtime.timeoutScheduler();
            java.util.concurrent.ScheduledFuture<?> pending = scheduler.schedule(() -> {}, 10, TimeUnit.SECONDS);
            runtime.close();
            assertThat(scheduler.isShutdown()).isTrue();
            assertThat(scheduler.awaitTermination(0, TimeUnit.NANOSECONDS))
                    .as("a shut-down dispatching scheduler with a pending timer entry is not terminated")
                    .isFalse();
            pending.cancel(false);
            assertThat(scheduler.awaitTermination(5, TimeUnit.SECONDS))
                    .as("cancelling the drained timer's last entry lets it terminate")
                    .isTrue();
        } finally {
            runtime.close();
            executor.shutdownNow();
        }
    }
}
