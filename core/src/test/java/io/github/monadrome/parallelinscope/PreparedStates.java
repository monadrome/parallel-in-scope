package io.github.monadrome.parallelinscope;

import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.google.common.base.Ticker;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.common.util.concurrent.Uninterruptibles;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * Share a setup here once a second race test needs it or a registered race claim names its
 * topology. Using one factory per topology gives every test the same fixes. Keep single-use
 * probes and workload fixtures in the tests that own them.
 */
final class PreparedStates {

    private PreparedStates() {}

    private static ParRuntimeDeadlines deadlines(ParRuntime runtime) throws ReflectiveOperationException {
        Field field = ParRuntime.class.getDeclaredField("deadlines");
        field.setAccessible(true);
        return (ParRuntimeDeadlines) com.google.common.base.Verify.verifyNotNull(field.get(runtime));
    }

    /** Distinguish the pool's interrupt from the shutdown owner's final restoration. */
    abstract static class ShutdownCaller extends Thread {
        int restores;

        final void signal() {
            super.interrupt();
        }

        @Override
        public final void interrupt() {
            restores++;
            super.interrupt();
        }
    }

    /** Record which caller created each service. */
    static final class ServiceThreads implements ThreadFactory {
        final List<Thread> threads = new CopyOnWriteArrayList<>();
        final List<Thread> callers = new CopyOnWriteArrayList<>();

        @Override
        public Thread newThread(Runnable command) {
            callers.add(Thread.currentThread());
            Thread worker = new Thread(command, "application-service-" + callers.size());
            worker.setDaemon(true);
            threads.add(worker);
            return worker;
        }
    }

    /** Hold the first creation before the pool has a worker, then let the next caller retry. */
    static final class FirstTimerRefusal implements ThreadFactory {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final IllegalStateException refused = new IllegalStateException("first timer refused");
        final AtomicInteger attempts = new AtomicInteger();

        @Override
        public Thread newThread(Runnable command) {
            if (attempts.incrementAndGet() == 1) {
                entered.countDown();
                if (!Uninterruptibles.awaitUninterruptibly(release, 10, TimeUnit.SECONDS)) {
                    throw new AssertionError("first start was never released");
                }
                throw refused;
            }
            return new ThreadFactoryBuilder().setDaemon(true).build().newThread(command);
        }
    }

    /** Start through the runtime before a test submits work directly to the timer. */
    static ScheduledThreadPoolExecutor startedDeadlineTimer(ParRuntime runtime) throws ReflectiveOperationException {
        runtime.timeoutScheduler().schedule(() -> {}, 1, TimeUnit.DAYS).cancel(false);
        return deadlineTimer(runtime);
    }

    /** The real clock worker, before dispatch to the separate timeout action pool. */
    static ScheduledThreadPoolExecutor deadlineTimer(ParRuntime runtime) throws ReflectiveOperationException {
        Field field = ParRuntimeDeadlines.class.getDeclaredField("timerService");
        field.setAccessible(true);
        return (ScheduledThreadPoolExecutor) com.google.common.base.Verify.verifyNotNull(field.get(deadlines(runtime)));
    }

    /** One ordinary task at each public terminal, with optional assembly on the same entry. */
    enum Terminal {
        BATCH,
        BATCH_COMBINE,
        GROUP,
        GROUP_COMBINE,
        RACE;

        ScopeTermination run(Par par, ListenableFuture<?> stop, Duration grace, Supplier<String> work) {
            if (this == GROUP || this == GROUP_COMBINE) {
                GroupStep group = par.runtime()
                        .group("scope", Duration.ofSeconds(30))
                        .cancelOn(stop)
                        .closeGrace(grace)
                        .revokeBindingsOnClose()
                        .par(TaskKey.<String>named("member"), par, work::get);
                return this == GROUP
                        ? group.runAll().termination()
                        : group.combine(TaskKey.named("combine"), par, values -> values.valueAt(0))
                                .runAll()
                                .termination();
            }
            MappedBatch<String> batch = par.batch("scope", Duration.ofSeconds(30))
                    .cancelOn(stop)
                    .closeGrace(grace)
                    .revokeBindingsOnClose()
                    .map(Collections.singleton(1), ignored -> work.get());
            if (this == RACE) {
                return batch.raceK(1).termination();
            }
            return this == BATCH
                    ? batch.runAll().termination()
                    : batch.combine(par, values -> values.get(0)).runAll().termination();
        }
    }

    /** Real diagnostic thread, captured to check departure after a handler is released. */
    static Announcements recordingAnnouncements(CompletableFuture<Thread> worker) {
        ThreadFactory daemons = new ThreadFactoryBuilder().setDaemon(true).build();
        return Announcements.isolated(command -> {
            Thread thread = daemons.newThread(command);
            worker.complete(thread);
            return thread;
        });
    }

    /** Pause a real diagnostic worker before its first read. */
    static Announcements delayedAnnouncements(CompletableFuture<Thread> worker, CountDownLatch release) {
        ThreadFactory daemons = new ThreadFactoryBuilder().setDaemon(true).build();
        return Announcements.isolated(command -> {
            Thread thread = daemons.newThread(() -> {
                if (Uninterruptibles.awaitUninterruptibly(release, 10, TimeUnit.SECONDS)) {
                    command.run();
                }
            });
            worker.complete(thread);
            return thread;
        });
    }

    /** Select the channel for runtime shutdown checks without changing the public builder. */
    static AutoCloseable useAnnouncements(Announcements delivery) {
        return mockStatic(
                Announcements.class,
                call -> call.getMethod().getName().equals("isolated") ? delivery : call.callRealMethod());
    }

    /** Replace one shutdown target for fault injection. Always release the real service separately. */
    static AutoCloseable replaceRuntimeService(ParRuntime runtime, String name, ExecutorService replacement)
            throws ReflectiveOperationException {
        ParRuntimeDeadlines services = deadlines(runtime);
        Field field = ParRuntimeDeadlines.class.getDeclaredField(name);
        field.setAccessible(true);
        ExecutorService real = (ExecutorService) field.get(services);
        field.set(services, replacement);
        return real::shutdownNow;
    }

    /** A running member whose cancellation hook can hold up the token completion listener. */
    static final class AbortingMember {
        final ManualClock clock = new ManualClock();
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch aborting = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CompletableFuture<Integer> timersAtInterrupt = new CompletableFuture<>();

        Thread worker(Runnable command) {
            return new Thread(command) {
                @Override
                public void interrupt() {
                    // A check after cancellation returns would also see the ordinary release listener.
                    timersAtInterrupt.complete(clock.pendingHandles());
                    super.interrupt();
                }
            };
        }

        String execute() {
            try (Checkpoints.Registration ignored = Checkpoints.onCancellation(() -> {
                aborting.countDown();
                if (!release.await(12, TimeUnit.SECONDS)) {
                    throw new AssertionError("the controller did not release the abort hook");
                }
            })) {
                running.countDown();
                if (!Uninterruptibles.awaitUninterruptibly(release, 12, TimeUnit.SECONDS)) {
                    throw new AssertionError("the controller did not release the member");
                }
                return "finished";
            }
        }
    }

    /** Two armed workers. Either can be the first callback in the original listener pass. */
    static final class PausedCancellation {
        final SettableFuture<Void> request = SettableFuture.create();
        final CountDownLatch ready = new CountDownLatch(2);
        final CountDownLatch firstAbort = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
        final CountDownLatch exited = new CountDownLatch(2);
        final ConcurrentLinkedQueue<String> events = new ConcurrentLinkedQueue<>();
        final AtomicInteger notices = new AtomicInteger();
        final CompletableFuture<Integer> timersAtSecondAbort = new CompletableFuture<>();
        private final AtomicInteger aborts = new AtomicInteger();
        private final ManualClock clock;

        PausedCancellation(ManualClock clock) {
            this.clock = clock;
        }

        int execute() {
            var context = com.google.common.base.Verify.verifyNotNull(TaskExecutionContext.current());
            context.multiTaskContext().cancellationToken().addStateListener(state -> notices.incrementAndGet());
            try (var ignored = Checkpoints.onCancellation(this::abort)) {
                ready.countDown();
                if (resume.await(10, TimeUnit.SECONDS)) {
                    throw new AssertionError("rollback left the worker running until the broadcaster resumed");
                }
                throw new AssertionError("rollback did not interrupt the worker");
            } catch (InterruptedException expected) {
                events.add("interrupt");
                return 1;
            } finally {
                exited.countDown();
            }
        }

        private void abort() throws InterruptedException {
            events.add("abort");
            if (aborts.incrementAndGet() == 1) {
                firstAbort.countDown();
                if (!resume.await(12, TimeUnit.SECONDS)) {
                    throw new AssertionError("the controller did not release the first abort");
                }
            } else {
                timersAtSecondAbort.complete(clock.pendingHandles());
            }
        }
    }

    /** A running parent token with one linked child; construction wires parent-to-child propagation. */
    static TokenPair parentChild() {
        CancellationToken parent = CancellationToken.create();
        return new TokenPair(parent, new CancellationToken(parent));
    }

    /** A cancelled parent token with one child constructed after the cancellation committed. */
    static TokenPair parentChildWithCancelledParent() {
        CancellationToken parent = CancellationToken.create();
        parent.cancel();
        return new TokenPair(parent, new CancellationToken(parent));
    }

    /** A resolved single-task scope with a 30-second deadline and no bound work, as a running task sees it. */
    static MultiTaskContext singleTaskScope(String name) {
        return MultiTaskContext.resolve(MultiTaskContext.resolution(
                BatchOptions.timeout(name, Duration.ofSeconds(30)).spec(), 1));
    }

    /** An unstarted task with its own single-task scope and no execution tracker. */
    static TaskExecutionContext singleTaskContext(String name) {
        return new TaskExecutionContext(
                singleTaskScope(name), 0, Ticker.systemTicker().read());
    }

    /** A tracked task whose executor and timing setting come from the supplied runtime binding. */
    static TaskExecutionContext trackedTaskContext(Par par, BatchOptions options) {
        MultiTaskContext unit = MultiTaskContext.resolve(
                MultiTaskContext.resolution(options.spec(), 1).executor(par));
        ExecutionRecord record = ExecutionExitTracker.create(1).register(unit);
        return new TaskExecutionContext(unit, 0, Ticker.systemTicker().read(), record);
    }

    /** Pauses context restoration after user code exits and before its result reaches the future. */
    static TransmittableThreadLocal<String> pauseAfterExecution(CountDownLatch exited, CountDownLatch publish) {
        return new TransmittableThreadLocal<String>() {
            @Override
            protected void afterExecute() {
                exited.countDown();
                Uninterruptibles.awaitUninterruptibly(publish);
            }
        };
    }

    /** A queued combine has no running context from which to read its token. */
    static CancellationToken taskToken(TaskFuture<?> task) throws ReflectiveOperationException {
        var field = Task.class.getDeclaredField("token");
        field.setAccessible(true);
        return (CancellationToken) com.google.common.base.Verify.verifyNotNull(field.get(task));
    }

    /** Install a probe after the group classifies the first member and before its singleton join. */
    static TaskGroup<?> beforeMemberJoin(GroupScheduleFixture fixture, Callable<String> first, Runnable probe) {
        return fixture.runtime.whileOpen(() -> {
            var prepared = new AtomicReference<TaskGroup<?>>();
            var request = new SimpleForwardingListenableFuture<Void>(SettableFuture.create()) {
                @Override
                public void addListener(Runnable listener, Executor executor) {
                    super.addListener(listener, executor);
                    com.google.common.base.Verify.verifyNotNull(prepared.get())
                            .futureAt(0)
                            .addListener(probe, Runnable::run);
                }
            };
            var definition = new TaskGroupDefinition(
                    "long",
                    GroupScheduleFixture.LIMIT,
                    ScopeSettings.DEFAULTS.joinPolicy(JoinPolicy.AWAIT_ALL).cancelOn(request),
                    List.of(
                            new TaskGroupDefinition.Slot(
                                    GroupScheduleFixture.FIRST, fixture.queued, GroupScheduleFixture.budget(30)),
                            new TaskGroupDefinition.Slot(
                                    GroupScheduleFixture.SECOND, fixture.queued, TaskOptions.inheritTimeout())),
                    null);
            var bindings = new TaskGroupPreparation.RunBindings(
                    new Callable<?>[] {first, () -> "healthy"}, new AdoptedSource[2], null);
            var admission = new ParRuntime.Admission();
            TaskGroup<?> group = TaskGroupPreparation.prepare(fixture.runtime, definition, bindings, admission);
            prepared.set(group);
            group.start(fixture.runtime, definition, admission);
            group.submitPrepared(fixture.runtime, admission);
            return group;
        });
    }

    /** Keep every refused worker live until cancellation has reached the remaining inputs. */
    static final class RefusingWorkers implements AutoCloseable {
        final List<ExecutionPhaseHintFuture<Void>> tasks = new ArrayList<>();
        private final List<Thread> workers = new ArrayList<>();
        private final CountDownLatch entered;
        private final CountDownLatch release = new CountDownLatch(1);

        RefusingWorkers(Throwable... refusals) {
            entered = new CountDownLatch(refusals.length);
            for (Throwable refusal : refusals) {
                var task = ExecutionPhaseHintFuture.<Void>create(() -> {
                    entered.countDown();
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new AssertionError("worker was not released");
                    }
                    return null;
                });
                tasks.add(task);
                workers.add(new Thread(task) {
                    @Override
                    public void interrupt() {
                        throwUnchecked(refusal);
                    }
                });
            }
        }

        void start() throws InterruptedException {
            workers.forEach(Thread::start);
            if (!entered.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("workers did not enter");
            }
        }

        @Override
        public void close() throws InterruptedException {
            release.countDown();
            for (Thread worker : workers) {
                worker.join(2000);
                if (worker.isAlive()) {
                    throw new AssertionError("worker did not exit");
                }
            }
        }
    }

    /** A source that records the listener, then lets a checked exception escape registration. */
    static ListenableFuture<Void> failingSignal(SettableFuture<Void> signal, Exception failure) {
        return new SimpleForwardingListenableFuture<Void>(signal) {
            @Override
            public void addListener(Runnable listener, Executor executor) {
                super.addListener(listener, executor);
                throwUnchecked(failure);
            }
        };
    }

    /** Model a non-Java callback that can throw a checked exception through an unchecked signature. */
    @SuppressWarnings("unchecked")
    static <E extends Throwable> void throwUnchecked(Throwable failure) throws E {
        throw (E) failure;
    }

    /** Binds the token to one never-completing task future and returns it. */
    static <T> SettableFuture<T> bindSingleton(
            CancellationToken token, ListenableFuture<?> submitCanceller, ScheduledExecutorService timer) {
        SettableFuture<T> task = SettableFuture.create();
        ScopeJoin.bind(token, Collections.singletonList(task), submitCanceller, timer);
        return task;
    }

    /**
     * Binds the token under {@link JoinPolicy#AWAIT_ALL} to {@code count} never-completing task
     * futures, with no submission pipeline, and returns them in bind order.
     */
    static List<SettableFuture<String>> bindAwaitingAll(
            CancellationToken token, int count, ScheduledExecutorService timer) {
        List<SettableFuture<String>> futures = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            futures.add(SettableFuture.create());
        }
        ScopeJoin.bind(token, futures, Futures.immediateVoidFuture(), timer, JoinPolicy.AWAIT_ALL);
        return futures;
    }

    /** Window futures whose callables return their own index, as prepared for window submissions. */
    static List<ExecutionPhaseHintFuture<Integer>> indexFutures(int size) {
        Callable<Integer>[] callables = new Callable[size];
        Arrays.setAll(callables, index -> () -> index);
        return Arrays.stream(callables).map(ExecutionPhaseHintFuture::create).collect(Collectors.toList());
    }

    /** A resolved batch unit with a forced timeout and bounded parallelism for window submissions. */
    static MultiTaskContext windowUnit(String name, int parallelism, int taskCount) {
        return MultiTaskContext.resolve(MultiTaskContext.resolution(
                BatchOptions.timeout(name, Duration.ofSeconds(30))
                        .parallelism(parallelism)
                        .spec(),
                taskCount));
    }

    /**
     * Installs a spy on a refill driver's atomic field while the initial handoff is under
     * test control. The completion listener captures the driver. Keep that dependency here
     * so neither race needs a callback in the production drain loop.
     */
    static <T> T spyRefillField(Runnable listener, String name, Class<T> type) throws ReflectiveOperationException {
        for (Field capture : listener.getClass().getDeclaredFields()) {
            if (capture.getType().getEnclosingClass() != SlidingWindowSubmitter.class) {
                continue;
            }
            capture.setAccessible(true);
            Object driver = capture.get(listener);
            Field field = driver.getClass().getDeclaredField(name);
            field.setAccessible(true);
            T probe = spy(type.cast(field.get(driver)));
            field.set(driver, probe);
            return probe;
        }
        throw new AssertionError("missing refill listener");
    }

    /** Capture real, still unbound tasks and their grants. Optionally stop at the second preparation. */
    static AutoCloseable capturePreparations(
            List<ExecutionPhaseHintFuture<?>> prepared,
            List<ResolvedBindings> grants,
            @Nullable Throwable secondFailure) {
        return mockStatic(TaskSubmissions.class, call -> {
            if (!call.getMethod().getName().equals("prepare")) {
                return call.callRealMethod();
            }
            if (secondFailure != null && prepared.size() == 1) {
                throw secondFailure;
            }
            ExecutionPhaseHintFuture<?> task = (ExecutionPhaseHintFuture<?>) call.callRealMethod();
            prepared.add(task);
            grants.add(call.getArgument(1));
            return task;
        });
    }

    /** Observe the real budget calculation on the submitting thread before either cleanup wait. */
    static AutoCloseable sampleAdmissionAtCleanup(ParRuntime runtime, CompletableFuture<Integer> active) {
        return mockStatic(ExecutionExitTracker.class, call -> {
            if (call.getMethod().getName().equals("closeGraceBudgetNanos")) {
                active.complete(runtime.snapshot().activeAdmissions());
            }
            return call.callRealMethod();
        });
    }

    /** Fail on the admitting thread after a real executor handoff but before the batch can be returned. */
    static AutoCloseable failBatchAssembly(CountDownLatch entered, Throwable failure) {
        return mockStatic(TaskBatch.class, call -> {
            if (!call.getMethod().getName().equals("of")) {
                return call.callRealMethod();
            }
            if (!entered.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("mapper did not enter");
            }
            throw failure;
        });
    }

    /** Completed execution with separately controlled observation publication and owned inputs. */
    static TaskBatch<Integer> observedBatch(
            TaskObservation<Integer> observation, Duration grace, BindingLifetime bindings) {
        CancellationToken token = CancellationToken.create();
        ExecutionPhaseHintFuture<Integer> future = ExecutionPhaseHintFuture.create(() -> 7);
        future.observation(observation);
        Task<Integer> task = Task.of("observed", token, future);
        future.run();
        return TaskBatch.of(
                ExecutionExitTracker.empty(),
                Futures.immediateVoidFuture(),
                Collections.singletonList(task),
                token,
                grace,
                bindings);
    }

    /** One execution slot registered with its tracker, as a submitted window element carries it. */
    static ExecutionRecord trackedSlot(String name) {
        return ExecutionExitTracker.create(1).register(singleTaskScope(name));
    }

    /**
     * A batch named {@code "batch"} over the given element futures, all owned by {@code token},
     * with no submission pipeline or execution slots: the elements settle in whatever order the
     * test completes them, independently of their input order.
     */
    static <T> TaskBatch<T> batchOver(CancellationToken token, List<? extends ListenableFuture<T>> elements) {
        return batchOver(token, elements, null);
    }

    /** {@link #batchOver(CancellationToken, List)} with an explicit close grace. */
    static <T> TaskBatch<T> batchOver(
            CancellationToken token, List<? extends ListenableFuture<T>> elements, @Nullable Duration closeGrace) {
        return batchOver(token, elements, closeGrace, Futures.immediateVoidFuture());
    }

    /** An element batch with a separately controlled submission signal. */
    static <T> TaskBatch<T> batchOver(
            CancellationToken token,
            List<? extends ListenableFuture<T>> elements,
            @Nullable Duration closeGrace,
            ListenableFuture<?> submission) {
        List<Task<T>> views = elements.stream()
                .map(element -> Task.of("batch", token, element))
                .collect(Collectors.toList());
        return TaskBatch.of(ExecutionExitTracker.empty(), submission, views, token, closeGrace);
    }

    /**
     * Binds a first-{@code k} race over the views of {@code batch}, as {@code MappedBatch.raceK} does, with
     * no submission pipeline. Listeners a test registered on the views' settle terminations before
     * this call run before the race reads them.
     */
    static <T> QuorumRace raceOver(CancellationToken token, TaskBatch<T> batch, int k, ScheduledExecutorService timer) {
        return raceOver(token, batch, k, timer, () -> {});
    }

    /**
     * Binds a race as {@link #raceOver(CancellationToken, TaskBatch, int, ScheduledExecutorService)}
     * does, with {@code firstListener} registered on the race before the bind, so it runs on race
     * completion ahead of the token's own bridge to child tokens.
     */
    static <T> QuorumRace raceOver(
            CancellationToken token,
            TaskBatch<T> batch,
            int k,
            ScheduledExecutorService timer,
            Runnable firstListener) {
        List<Task<T>> views =
                batch.results().stream().map(view -> (Task<T>) view).collect(Collectors.toList());
        QuorumRace race = new QuorumRace(token, k, views);
        race.addListener(firstListener, Runnable::run);
        race.bindRace(Futures.immediateVoidFuture(), timer);
        return race;
    }

    /** A parent token and its linked child. */
    static final class TokenPair {
        private final CancellationToken parent;
        private final CancellationToken child;

        private TokenPair(CancellationToken parent, CancellationToken child) {
            this.parent = parent;
            this.child = child;
        }

        /** The token whose terminal state propagates to the child. */
        CancellationToken parent() {
            return parent;
        }

        /** The token that reports propagated cancellation when the parent commits. */
        CancellationToken child() {
            return child;
        }
    }
}
