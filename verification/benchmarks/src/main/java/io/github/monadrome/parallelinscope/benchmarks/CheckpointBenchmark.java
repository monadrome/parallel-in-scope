package io.github.monadrome.parallelinscope.benchmarks;

import static com.google.common.base.Verify.verify;
import static io.github.monadrome.parallelinscope.benchmarks.BenchmarkRuntime.TIMEOUT;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

/** Amortize one direct scope over a fixed number of cooperative checks on the JMH caller. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Thread)
public class CheckpointBenchmark {
    private static final int REPETITIONS = 64;
    private static final TaskKey<Void> TASK = TaskKey.named("probe");

    public enum Probe {
        CHECKPOINT,
        RAW,
        REMAINING,
        REGISTER,
        FUTURE,
        TIMED_FUTURE,
        LATCH,
        TIMED_LATCH,
        CONDITION_TIMEOUT,
        QUEUE,
        PERMIT,
        LOCK,
        SLEEP_ZERO,
        JOIN,
        TIMED_JOIN,
        TERMINATION,
        TIMED_TERMINATION,
        PROPAGATE
    }

    @Param
    public Probe probe;

    private final Future<Integer> ready = Futures.immediateFuture(1);
    private final CountDownLatch open = new CountDownLatch(0);
    private final BlockingQueue<Integer> queue = new ArrayBlockingQueue<>(1);
    private final Semaphore permit = new Semaphore(1);
    private final Lock lock = new ReentrantLock();
    private final Condition condition = lock.newCondition();
    private final Exception ordinaryFailure = new IllegalStateException("ordinary failure");
    private final ExecutorService stopped = Executors.newSingleThreadExecutor();
    private Thread finished;
    private final ExecutorService direct = MoreExecutors.newDirectExecutorService();
    private Par par;

    @Setup
    public void prepare() throws InterruptedException, ExecutionException, TimeoutException {
        try {
            finished = stopped.submit(Thread::currentThread).get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } finally {
            verify(MoreExecutors.shutdownAndAwaitTermination(stopped, TIMEOUT), "probe executor did not stop");
        }
        finished.join(TIMEOUT.toMillis());
        verify(!finished.isAlive(), "probe thread is still running");
        ParId id = ParId.of("inline");
        par = ParRuntime.builder().register(id, direct).build().par(id);
    }

    @TearDown
    public void close() throws InterruptedException {
        BenchmarkRuntime.drain(par.runtime(), direct);
    }

    @Benchmark
    @OperationsPerInvocation(REPETITIONS)
    public TaskGroupResult<Void> inScope(Blackhole sink) {
        return par.runtime()
                .group("check", TIMEOUT)
                .par(TASK, par, () -> {
                    for (int i = 0; i < REPETITIONS; i++) {
                        check(sink);
                    }
                    return null;
                })
                .runAll()
                .orThrow();
    }

    private void check(Blackhole sink) throws Exception {
        switch (probe) {
            case CHECKPOINT:
                Checkpoints.checkpoint();
                break;
            case RAW:
                Checkpoints.rawCheckpoint();
                break;
            case REMAINING:
                sink.consume(Checkpoints.remaining());
                break;
            case REGISTER:
                Checkpoints.onCancellation(() -> {}).close();
                break;
            case FUTURE:
                sink.consume(Checkpoints.checkGet(ready));
                break;
            case TIMED_FUTURE:
                sink.consume(Checkpoints.checkGet(ready, TIMEOUT));
                break;
            case LATCH:
                Checkpoints.checkAwait(open);
                break;
            case TIMED_LATCH:
                verify(Checkpoints.checkAwait(open, TIMEOUT), "latch unavailable");
                break;
            case CONDITION_TIMEOUT:
                lock.lock();
                try {
                    verify(!Checkpoints.checkAwait(condition, Duration.ZERO), "expected a timeout");
                } finally {
                    lock.unlock();
                }
                break;
            case QUEUE:
                Checkpoints.checkPut(queue, 1);
                sink.consume(Checkpoints.checkTake(queue));
                break;
            case PERMIT:
                verify(Checkpoints.checkTryAcquire(permit, TIMEOUT), "permit unavailable");
                permit.release();
                break;
            case LOCK:
                verify(Checkpoints.checkTryLock(lock, TIMEOUT), "lock unavailable");
                lock.unlock();
                break;
            case SLEEP_ZERO:
                Checkpoints.checkSleep(Duration.ZERO);
                break;
            case JOIN:
                Checkpoints.checkJoin(finished);
                break;
            case TIMED_JOIN:
                Checkpoints.checkJoin(finished, TIMEOUT);
                break;
            case TERMINATION:
                Checkpoints.checkAwaitTermination(stopped);
                break;
            case TIMED_TERMINATION:
                verify(Checkpoints.checkAwaitTermination(stopped, TIMEOUT), "executor still running");
                break;
            case PROPAGATE:
                Checkpoints.propagateCancellation(ordinaryFailure);
                break;
            default:
                throw new AssertionError(probe);
        }
    }
}
