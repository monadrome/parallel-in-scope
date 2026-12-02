package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.errorprone.annotations.CheckReturnValue;
import java.time.Duration;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Immutable options of one {@link Par#map} batch: its name, its requested parallelism, and the
 * execution policy applied to every element.
 *
 * <p>A batch is a fan-out over homogeneous input: its identity is shared by all elements, and its
 * concurrency limit controls the sliding window. Timeout and enqueue rejection form the execution
 * policy. {@link #cancelOn(ListenableFuture)} adds an optional caller-owned cancellation input for
 * the whole scope, and {@link #joinPolicy(JoinPolicy)} chooses whether one failed element ends the
 * batch or every element runs to completion.
 *
 * <p>The timeout is a forced explicit choice between {@link #inheritTimeout(String)} and {@link
 * #timeout(String, Duration)}; inheriting requires an enclosing scoped task at map time. Every
 * wither returns a new instance.
 */
@CheckReturnValue
public final class BatchOptions {

    /**
     * Returns batch options that inherit the enclosing scope's deadline.
     *
     * @param name the batch name
     * @throws NullPointerException if {@code name} is null
     * @throws IllegalArgumentException if {@code name} is blank
     */
    public static BatchOptions inheritTimeout(String name) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns batch options with an explicit timeout for the whole batch.
     *
     * <p>Any positive duration is accepted. One whose deadline does not fit the clock range
     * resolves to the latest representable deadline: it remains a finite execution deadline and
     * still determines the default cleanup budget, never meaning "no deadline".
     *
     * @param name the batch name
     * @param timeout the positive execution timeout
     * @throws NullPointerException if {@code name} or {@code timeout} is null
     * @throws IllegalArgumentException if {@code name} is blank, or if {@code timeout} is negative or zero
     */
    public static BatchOptions timeout(String name, Duration timeout) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns a copy of these options with the given requested parallelism.
     *
     * @throws IllegalArgumentException if {@code parallelism} is not positive
     */
    public BatchOptions parallelism(int parallelism) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns a copy of these options with the given enqueue-rejection policy.
     *
     * <p>The policy is honored only when the registered executor's queue is a {@link
     * SubmissionAwareBlockingQueue}; with any other queue, enqueue rejection is never triggered and this flag
     * is inert.
     */
    public BatchOptions rejectEnqueue(boolean rejectEnqueue) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns a copy with the cleanup budget used by {@link Par#map} after results settle, waiting
     * for direct task executions and their final observations before returning.
     *
     * <p>The budget starts after result convergence. {@link Duration#ZERO} checks exit without
     * waiting. When unset, the budget is derived from the remaining execution deadline. A run that
     * ends at its deadline has no remaining budget: unless a grace was set explicitly, its derived
     * cleanup wait is zero and executions still unwinding are not awaited. A terminal
     * cancellation result can coexist with an execution still closing resources; inspect {@link
     * TaskBatchResult#executionExitConfirmed()} for the frozen direct-execution exit status.
     *
     * @throws NullPointerException if {@code closeGrace} is null
     * @throws IllegalArgumentException if {@code closeGrace} is negative
     */
    public BatchOptions closeGrace(Duration closeGrace) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns a copy that cancels the batch when {@code signal} completes successfully, fails, or
     * is cancelled. The source remains caller-owned: the library never completes or cancels it.
     *
     * <p>Like a deadline or fail-fast, the cancellation interrupts running executions; there is no
     * non-interrupting variant. Interruption is cooperative and does not guarantee that arbitrary
     * IO or user code stops. The source takes effect at execution admission, before
     * any execution can start; an empty batch returns successfully without registering.
     *
     * @throws NullPointerException if {@code signal} is null
     */
    public BatchOptions cancelOn(ListenableFuture<?> signal) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns a copy with the given join policy; the default is {@link JoinPolicy#FAIL_FAST}.
     *
     * <p>Under {@link JoinPolicy#AWAIT_ALL} a failed element ends only itself: the other elements,
     * including those the sliding window has not submitted yet, run to completion, and the result
     * holds every element's own outcome. The batch deadline and {@link #cancelOn(ListenableFuture)}
     * still cancel every unfinished element. The batch termination is the first failure in input
     * order, which {@link TaskBatchResult#orThrow()} throws.
     *
     * @throws NullPointerException if {@code joinPolicy} is null
     */
    public BatchOptions joinPolicy(JoinPolicy joinPolicy) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * The batch name; every element of the batch shares it.
     */
    public String name() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Requested parallelism; always positive. The default {@link Integer#MAX_VALUE} places no limit
     * beyond the batch size — the effective limit is the task count. Set a lower value to bound the
     * sliding window.
     */
    public int parallelism() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * The explicit execution timeout; empty means the enclosing scope's deadline is inherited.
     */
    public Optional<Duration> timeout() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns whether enqueue refusal is requested; it has effect only with a {@link
     * SubmissionAwareBlockingQueue}.
     */
    public boolean rejectEnqueue() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * The explicit post-convergence cleanup budget used by {@link Par#map}; empty means the budget
     * is derived from the batch's remaining deadline.
     */
    public Optional<Duration> closeGrace() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * The join policy; {@link JoinPolicy#FAIL_FAST} unless set.
     */
    public JoinPolicy joinPolicy() {
        throw new UnsupportedOperationException("sanitized API view");
    }
}
