package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Properties of {@code design/execution-future-simplification.md}. */
class ExecutionPhasePropertyTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void handoffPreservesIdentityAndOnlyTheFirstRunCanEnter(boolean interrupt) throws Exception {
        for (boolean early : List.of(true, false)) {
            for (boolean fail : List.of(true, false)) {
                String input = "cancelFirst=" + early + " failure=" + fail;
                AtomicInteger calls = new AtomicInteger();
                Object value = new Object();
                Exception failure = new Exception();
                PreparedTaskFixture prepared = new PreparedTaskFixture(() -> {
                    calls.incrementAndGet();
                    if (fail) throw failure;
                    return value;
                });
                List<Runnable> commands = new ArrayList<>();
                ExecutorService direct = MoreExecutors.newDirectExecutorService();
                AtomicInteger submissions = new AtomicInteger();
                try {
                    prepared.command.submitPrepared(new ForwardingExecutorService() {
                        @Override
                        protected ExecutorService delegate() {
                            return direct;
                        }

                        @Override
                        public void execute(Runnable command) {
                            commands.add(command);
                        }

                        @Override
                        public Future<?> submit(Runnable command) {
                            submissions.incrementAndGet();
                            return super.submit(command);
                        }
                    });
                } finally {
                    direct.shutdownNow();
                }
                assertEquals(0, submissions.get(), input);
                assertEquals(1, commands.size(), input);
                assertSame(prepared.command, commands.get(0), input);
                assertEquals(ExecutionPhase.SUBMITTED, prepared.command.phase(), input);
                assertFalse(prepared.command.callableReleased(), input);
                if (early) assertTrue(prepared.task.cancel(interrupt), input);
                commands.get(0).run();
                assertFalse(prepared.task.cancel(interrupt), input);
                commands.get(0).run();
                assertEquals(early ? 0 : 1, calls.get(), input);
                assertEquals(
                        early ? ExecutionPhase.CANCELLED_BEFORE_RUN : ExecutionPhase.TERMINAL,
                        prepared.command.phase(),
                        input);
                assertEquals(early ? ExecutionState.SKIPPED : ExecutionState.EXITED, prepared.record.state(), input);
                assertTrue(prepared.command.callableReleased(), input);
                assertEquals(early, prepared.task.isCancelled(), input);
                assertEquals(early && interrupt, prepared.command.wasInterrupted(), input);
                TaskExitObservation<Object> exit = verifyNotNull(Futures.getDone(prepared.task.completionFuture()));
                if (early)
                    assertEquals(
                            TaskTermination.Kind.CANCELLED, exit.termination().kind(), input);
                else if (fail) assertSame(failure, exit.failure(), input);
                else assertSame(value, exit.result(), input);
            }
        }
    }
}
