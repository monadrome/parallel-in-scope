package io.github.monadrome.parallelinscope;

import static org.junit.jupiter.api.Assertions.*;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.google.common.collect.Collections2;
import com.google.common.util.concurrent.Futures;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Properties of {@code design/extension-and-wrapping.md}. */
class ExecutionWrappingPropertyTest {
    private static final TransmittableThreadLocal<List<Integer>> COPIES =
            new TransmittableThreadLocal<List<Integer>>() {
                @Override
                public List<Integer> copy(List<Integer> source) {
                    return new ArrayList<>(source);
                }
            };

    @Test
    void replayUsesTheIndividualPreparationSnapshotInAnyExecutionOrder() throws Exception {
        TransmittableThreadLocal<List<Integer>> local = COPIES;
        try {
            for (List<Integer> order : Collections2.permutations(List.of(0, 1, 2))) {
                List<List<Integer>> originals = new ArrayList<>();
                List<ExecutionPhaseHintFuture<Integer>> prepared = new ArrayList<>();
                List<List<Integer>> seen = new ArrayList<>();
                List<List<Integer>> listeners = new ArrayList<>();
                Exception failure = new Exception();
                for (int index = 0; index < 3; index++) {
                    int id = index;
                    List<Integer> original = new ArrayList<>(List.of(id));
                    originals.add(original);
                    if (id == 0) local.remove();
                    else local.set(original);
                    ExecutionPhaseHintFuture<Integer> command =
                            TaskSubmissions.prepare(PreparedStates.singleTaskContext("copy"), () -> {
                                List<Integer> captured = local.get();
                                seen.add(captured == null ? List.of() : List.copyOf(captured));
                                if (captured != null) captured.add(42);
                                local.set(new ArrayList<>());
                                if (id == 2) throw failure;
                                return id;
                            });
                    command.addListener(() -> listeners.add(local.get()), Runnable::run);
                    prepared.add(command);
                    original.add(-1);
                }

                List<Integer> worker = new ArrayList<>(List.of(99));
                local.set(worker);
                for (int id : order) {
                    String input = order + " id=" + id;
                    ExecutionPhaseHintFuture<Integer> command = prepared.get(id);
                    command.run();
                    if (id == 2)
                        assertSame(
                                failure,
                                assertThrows(ExecutionException.class, () -> Futures.getDone(command), input)
                                        .getCause(),
                                input);
                    else assertEquals(id, Futures.getDone(command), input);
                    assertEquals(id == 0 ? List.of() : List.of(id), seen.get(order.indexOf(id)), input);
                    assertSame(worker, listeners.get(order.indexOf(id)), input);
                    assertSame(worker, local.get(), input);
                    assertEquals(List.of(99), worker, input);
                    assertEquals(List.of(id, -1), originals.get(id), input);
                }
            }
        } finally {
            local.remove();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"return", "throw", "entryCancellation"})
    void evenAnUnsuccessfulFirstCallConsumesItsCapture(String outcome) throws Exception {
        AtomicInteger replays = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        TransmittableThreadLocal<String> local = new TransmittableThreadLocal<String>() {
            @Override
            protected void beforeExecute() {
                replays.incrementAndGet();
            }
        };
        TaskExecutionContext context = PreparedStates.singleTaskContext("once");
        Exception failure = new Exception();
        try {
            local.set("captured");
            Callable<String> command = TaskSubmissions.wrapScoped(context, () -> {
                calls.incrementAndGet();
                if (outcome.equals("throw")) throw failure;
                return local.get();
            });
            local.set("worker");
            if (outcome.equals("entryCancellation")) {
                context.multiTaskContext().cancellationToken().cancel();
                assertThrows(CheckpointCancellation.class, command::call);
            } else if (outcome.equals("throw")) assertSame(failure, assertThrows(Exception.class, command::call));
            else assertEquals("captured", command.call());
            assertEquals("worker", local.get());
            for (String worker : List.of("next", "again")) {
                local.set(worker);
                assertThrows(IllegalStateException.class, command::call);
                assertEquals(1, replays.get());
                assertEquals(outcome.equals("entryCancellation") ? 0 : 1, calls.get());
                assertEquals(worker, local.get());
            }
        } finally {
            local.remove();
        }
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void eachCallbackCapturesAtItsOwnBoundaryAndRestoresTheCompletingTask(boolean inTask) throws Exception {
        try (ContextReplayFixture fixture = new ContextReplayFixture()) {
            fixture.worker.submit(() -> {}).get(2, TimeUnit.SECONDS);
            AtomicInteger copies = new AtomicInteger();
            TransmittableThreadLocal<String> ttl = new TransmittableThreadLocal<String>() {
                @Override
                public String copy(String parent) {
                    copies.incrementAndGet();
                    return parent;
                }
            };
            try {
                TaskOptions registering = TaskOptions.timeout(ContextReplayFixture.LIMIT)
                        .binding(ContextReplayFixture.TENANT, "registration");
                Executor fixed = fixture.par
                        .submit(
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
                                                                        ContextReplayFixture.TENANT
                                                                                .find()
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
                                fixture.runtime
                                        .group("complete", ContextReplayFixture.LIMIT)
                                        .binding(ContextReplayFixture.TENANT, "active")
                                        .par(ContextReplayFixture.READ, fixture.par, () -> {
                                            complete.run();
                                            return ContextReplayFixture.TENANT.get();
                                        })
                                        .runAll()
                                        .orThrow();
                            } else {
                                complete.run();
                            }
                        };
                        if (otherThread) {
                            fixture.worker.submit(invoke).get(3, TimeUnit.SECONDS);
                        } else {
                            invoke.run();
                        }
                        assertTrue(ContextReplayFixture.TENANT.find().isEmpty());
                        assertNull(ttl.get());
                    }
                }
            } finally {
                ttl.remove();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void applicationInputsAreVisibleOnlyInTheBodyAndItsFinally(boolean asynchronous) throws Exception {
        try (ContextReplayFixture fixture = new ContextReplayFixture()) {
            fixture.worker.submit(() -> {}).get(2, TimeUnit.SECONDS);
            ExecutorService target = asynchronous ? fixture.worker : fixture.inline;
            for (boolean fail : new boolean[] {true, false}) {
                List<String> trace = new ArrayList<>();
                TransmittableThreadLocal<String> hook = new TransmittableThreadLocal<String>() {
                    @Override
                    protected void beforeExecute() {
                        trace.add("before-" + ContextReplayFixture.TENANT.find().orElse("-"));
                    }

                    @Override
                    protected void afterExecute() {
                        trace.add("after-" + ContextReplayFixture.TENANT.find().orElse("-"));
                    }
                };
                try {
                    hook.set("enabled");
                    TaskExecutionContext context = PreparedStates.singleTaskContext("task");
                    IllegalArgumentException failure = new IllegalArgumentException("failure");
                    ExecutionPhaseHintFuture<String> task = TaskSubmissions.prepare(
                            context,
                            ResolvedBindings.of(ScopeContext.empty().with(ContextReplayFixture.TENANT, "task")),
                            () -> {
                                try {
                                    trace.add("body-" + ContextReplayFixture.TENANT.get());
                                    if (fail) {
                                        throw failure;
                                    }
                                    return ContextReplayFixture.TENANT.get();
                                } finally {
                                    trace.add("finally-" + ContextReplayFixture.TENANT.get());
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
                    assertTrue(target.submit(
                                    () -> ContextReplayFixture.TENANT.find().isEmpty())
                            .get(2, TimeUnit.SECONDS));
                    assertTrue(task.callableReleased());
                    assertTrue(context.resolvedBindings().keys().isEmpty());
                } finally {
                    hook.remove();
                }
            }
        }
    }
}
