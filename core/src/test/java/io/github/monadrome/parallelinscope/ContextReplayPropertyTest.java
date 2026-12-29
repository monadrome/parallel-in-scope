package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.*;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class ContextReplayPropertyTest {
    private static final Duration LIMIT = Duration.ofSeconds(10);
    private static final ParId DIRECT = ParId.of("direct");
    private static final ScopeLocal<String> TENANT = ScopeLocal.named("tenant");
    private static final TaskKey<String> READ = TaskKey.named("read");
    private final ManualClock clock = new ManualClock();
    private final ExecutorService inline = MoreExecutors.newDirectExecutorService();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ParRuntime runtime = ParRuntime.builder()
            .ticker(clock.ticker())
            .timeoutScheduler(clock.scheduler())
            .register(DIRECT, inline)
            .build();
    private final Par par = runtime.par(DIRECT);

    @AfterEach
    void shutDown() {
        runtime.close();
        inline.shutdownNow();
        worker.shutdownNow();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void eachCallbackCapturesAtItsOwnBoundaryAndRestoresTheCompletingTask(boolean inTask) throws Exception {
        worker.submit(() -> {}).get(2, TimeUnit.SECONDS);
        AtomicInteger copies = new AtomicInteger();
        TransmittableThreadLocal<String> ttl = new TransmittableThreadLocal<String>() {
            @Override
            public String copy(String parent) {
                copies.incrementAndGet();
                return parent;
            }
        };
        try {
            TaskOptions registering = TaskOptions.timeout(LIMIT).binding(TENANT, "registration");
            Executor fixed = par.submit(
                            "register",
                            () -> {
                                ttl.set("creation");
                                return ContextExecutors.registrationContextExecutor();
                            },
                            registering)
                    .get(2, TimeUnit.SECONDS);
            Executor direct = ContextExecutors.directContextExecutor();
            assertEquals(1, copies.get());
            for (boolean otherThread : new boolean[] {false, true}) {
                for (boolean empty : new boolean[] {false, true}) {
                    Runnable complete = () -> {
                        try {
                            if (!empty) {
                                ttl.set("completion");
                            }
                            for (boolean fixedFirst : new boolean[] {true, false}) {
                                int before = copies.get();
                                Thread caller = Thread.currentThread();
                                TaskExecutionContext task = TaskExecutionContext.current();
                                IllegalStateException failure = new IllegalStateException("callback");
                                List<String> entries = new ArrayList<>();
                                Executor outer = fixedFirst ? fixed : direct;
                                Executor inner = fixedFirst ? direct : fixed;
                                assertSame(
                                        failure,
                                        assertThrows(
                                                IllegalStateException.class,
                                                () -> outer.execute(() -> {
                                                    assertSame(caller, Thread.currentThread());
                                                    assertSame(task, TaskExecutionContext.current());
                                                    entries.add(String.valueOf(ttl.get()));
                                                    ttl.set("edited");
                                                    try {
                                                        inner.execute(() -> {
                                                            assertSame(caller, Thread.currentThread());
                                                            assertSame(task, TaskExecutionContext.current());
                                                            entries.add(String.valueOf(ttl.get()));
                                                            assertEquals(
                                                                    inTask ? "active" : "-",
                                                                    TENANT.find()
                                                                            .orElse("-"));
                                                            ttl.remove();
                                                            throw failure;
                                                        });
                                                    } finally {
                                                        assertEquals("edited", ttl.get());
                                                        assertSame(task, TaskExecutionContext.current());
                                                    }
                                                })));
                                assertEquals(
                                        fixedFirst
                                                ? List.of("creation", "edited")
                                                : List.of(empty ? "null" : "completion", "creation"),
                                        entries);
                                assertEquals(empty ? null : "completion", ttl.get());
                                assertEquals(before + (!fixedFirst && empty ? 0 : 1), copies.get());
                                assertSame(task, TaskExecutionContext.current());
                            }
                        } finally {
                            ttl.remove();
                        }
                    };
                    Runnable invoke = () -> {
                        if (inTask) {
                            runtime.group("complete", LIMIT)
                                    .binding(TENANT, "active")
                                    .par(READ, par, () -> {
                                        complete.run();
                                        return TENANT.get();
                                    })
                                    .runAll()
                                    .orThrow();
                        } else {
                            complete.run();
                        }
                    };
                    if (otherThread) {
                        worker.submit(invoke).get(3, TimeUnit.SECONDS);
                    } else {
                        invoke.run();
                    }
                    assertTrue(TENANT.find().isEmpty());
                    assertNull(ttl.get());
                }
            }
        } finally {
            ttl.remove();
        }
    }

    private static List<Arguments> batchRuns() {
        List<Arguments> runs = new ArrayList<>();
        for (int size = 1; size <= 4; size++) {
            runs.add(Arguments.of("batch", size, size));
            runs.add(Arguments.of("combine", size, size));
            for (int quorum = 1; quorum <= size; quorum++) {
                runs.add(Arguments.of("race", size, quorum));
            }
        }
        return runs;
    }

    @ParameterizedTest
    @MethodSource("batchRuns")
    void refillAndTerminalUseTheAdmissionInputsOnAnUnrelatedCompletingTask(String mode, int size, int winners)
            throws Exception {
        List<Integer> items = new ArrayList<>();
        for (int index = 1; index <= size; index++) {
            items.add(index);
        }
        BlockingQueue<Runnable> commands = new LinkedBlockingQueue<>();
        ExecutorService capture = new ForwardingExecutorService() {
            @Override
            protected ExecutorService delegate() {
                return inline;
            }

            @Override
            public void execute(Runnable command) {
                commands.add(command);
            }
        };
        ParId slot = ParId.of("slot");
        SettableFuture<Object> cancel = SettableFuture.create();
        try (ParRuntime scopes = ParRuntime.builder().register(slot, capture).build()) {
            Par batch = scopes.par(slot);
            List<String> seen = new ArrayList<>();
            Future<List<String>> result = worker.submit(() -> {
                MappedBatch<String> work = batch.batch("items", LIMIT)
                        .parallelism(1)
                        .binding(TENANT, "admitted")
                        .cancelOn(cancel)
                        .map(items, i -> {
                            seen.add(i + "-" + TENANT.get());
                            return TENANT.get();
                        });
                if (mode.equals("race")) {
                    return work.raceK(winners).winnerValuesOrThrow();
                }
                if (mode.equals("combine")) {
                    return verifyNotNull(work.combine(batch, values -> {
                                seen.add("terminal-" + TENANT.get());
                                return values;
                            })
                            .runAll()
                            .terminalValueOrThrow());
                }
                return work.runAll().valuesOrThrow();
            });
            int count = winners + (mode.equals("combine") ? 1 : 0);
            List<String> expected = new ArrayList<>();
            for (int step = 0; step < count; step++) {
                Runnable command = verifyNotNull(commands.poll(2, TimeUnit.SECONDS));
                String caller = "caller-" + step;
                assertEquals(
                        caller,
                        par.submit(
                                        "release",
                                        () -> {
                                            TaskExecutionContext task = TaskExecutionContext.current();
                                            command.run();
                                            assertSame(task, TaskExecutionContext.current());
                                            return TENANT.get();
                                        },
                                        TaskOptions.timeout(LIMIT).binding(TENANT, caller))
                                .get(2, TimeUnit.SECONDS));
                expected.add((step == size ? "terminal" : Integer.toString(step + 1)) + "-admitted");
            }
            assertEquals(expected, seen);
            assertEquals(java.util.Collections.nCopies(winners, "admitted"), result.get(3, TimeUnit.SECONDS));
        } finally {
            cancel.set("done");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"inherit", "shadow", "omit"})
    void aNestedFailureAndAnExpiredEntryBothRestoreTheOuterStack(String input) throws Exception {
        IllegalStateException failure = new IllegalStateException("business");
        AtomicInteger entered = new AtomicInteger();
        List<String> trace = new ArrayList<>();
        TaskFuture<String> parent = par.submit(
                "parent",
                () -> {
                    TaskExecutionContext outer = TaskExecutionContext.current();
                    TaskOptions options = TaskOptions.inheritTimeout();
                    if (input.equals("shadow")) {
                        options = options.binding(TENANT, "child");
                    } else if (input.equals("omit")) {
                        options = options.inheritNone();
                    }
                    TaskGroupResult<Void> result = runtime.groupInheriting("inner")
                            .par(READ, par, options, () -> {
                                TaskExecutionContext child = TaskExecutionContext.current();
                                trace.add(TENANT.find().orElse("-"));
                                try {
                                    return par.batchInheriting("items")
                                            .binding(TENANT, "batch")
                                            .<Integer, String>map(List.of(1), i -> {
                                                TaskExecutionContext item = TaskExecutionContext.current();
                                                trace.add(TENANT.get());
                                                ManualClock late = new ManualClock();
                                                MultiTaskContext unit =
                                                        MultiTaskContext.resolve(MultiTaskContext.resolution(
                                                                        BatchOptions.timeout("expired", LIMIT)
                                                                                .spec(),
                                                                        1)
                                                                .ticker(late.ticker())
                                                                .timeoutScheduler(late.scheduler()));
                                                late.advanceWithoutFiring(LIMIT);
                                                TaskExecutionContext expired =
                                                        new TaskExecutionContext(unit, 0, System.nanoTime());
                                                ScopedCallable<Integer> call = new ScopedCallable<>(
                                                        expired,
                                                        ResolvedBindings.of(ScopeContext.empty()
                                                                .with(TENANT, "expired")),
                                                        entered::incrementAndGet);
                                                assertThrows(CancellationException.class, call::call);
                                                assertTrue(call.delegateReleased());
                                                assertSame(item, TaskExecutionContext.current());
                                                trace.add(TENANT.get());
                                                throw failure;
                                            })
                                            .runAll()
                                            .valuesOrThrow()
                                            .get(0);
                                } finally {
                                    assertSame(child, TaskExecutionContext.current());
                                    trace.add(TENANT.find().orElse("-"));
                                }
                            })
                            .runAll();
                    assertSame(failure, result.resultOf(READ).throwable());
                    assertSame(outer, TaskExecutionContext.current());
                    return TENANT.get();
                },
                TaskOptions.timeout(LIMIT).binding(TENANT, "parent"));
        assertEquals("parent", parent.get(2, TimeUnit.SECONDS));
        String expected = input.equals("inherit") ? "parent" : input.equals("shadow") ? "child" : "-";
        assertEquals(List.of(expected, "batch", "batch", expected), trace);
        assertEquals(0, entered.get());
        assertNull(TaskExecutionContext.current());
        assertTrue(TENANT.find().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void applicationInputsAreVisibleOnlyInTheBodyAndItsFinally(boolean asynchronous) throws Exception {
        worker.submit(() -> {}).get(2, TimeUnit.SECONDS);
        ExecutorService target = asynchronous ? worker : inline;
        for (boolean fail : new boolean[] {true, false}) {
            List<String> trace = new ArrayList<>();
            TransmittableThreadLocal<String> hook = new TransmittableThreadLocal<String>() {
                @Override
                protected void beforeExecute() {
                    trace.add("before-" + TENANT.find().orElse("-"));
                }

                @Override
                protected void afterExecute() {
                    trace.add("after-" + TENANT.find().orElse("-"));
                }
            };
            try {
                hook.set("enabled");
                TaskExecutionContext context = PreparedStates.singleTaskContext("task");
                IllegalArgumentException failure = new IllegalArgumentException("failure");
                ExecutionPhaseHintFuture<String> task = TaskSubmissions.prepare(
                        context, ResolvedBindings.of(ScopeContext.empty().with(TENANT, "task")), () -> {
                            try {
                                trace.add("body-" + TENANT.get());
                                if (fail) {
                                    throw failure;
                                }
                                return TENANT.get();
                            } finally {
                                trace.add("finally-" + TENANT.get());
                            }
                        });
                task.submitPrepared(target);
                if (fail) {
                    assertSame(
                            failure,
                            assertThrows(ExecutionException.class, () -> task.get(2, TimeUnit.SECONDS))
                                    .getCause());
                } else {
                    assertEquals("task", task.get(2, TimeUnit.SECONDS));
                }
                assertEquals(List.of("before--", "body-task", "finally-task", "after--"), trace);
                // The future settles before its runner drops the callable. A later command waits for both.
                assertTrue(target.submit(() -> TENANT.find().isEmpty()).get(2, TimeUnit.SECONDS));
                assertTrue(task.callableReleased());
                assertTrue(context.resolvedBindings().keys().isEmpty());
            } finally {
                hook.remove();
            }
        }
    }
}
