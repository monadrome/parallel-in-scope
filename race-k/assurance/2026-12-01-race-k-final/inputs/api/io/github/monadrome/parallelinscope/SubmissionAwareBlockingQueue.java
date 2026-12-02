package io.github.monadrome.parallelinscope;

import com.google.common.util.concurrent.ForwardingBlockingQueue;
import io.github.monadrome.queues.ResizableBlockingQueue;
import java.util.concurrent.BlockingQueue;
import org.jspecify.annotations.Nullable;

/**
 * Bounded blocking queue that lets a submitting unit refuse enqueueing.
 *
 * <p>When the submitting unit sets {@code rejectEnqueue}, {@link #offer(Object)} returns {@code
 * false} instead of queueing the task. The pool can then grow a worker or invoke its rejection
 * handler rather than buffer the task behind existing work.
 *
 * <p>Note what that means for the pool as a whole: a refused {@code offer} does not by itself run
 * anything on the caller. {@code ThreadPoolExecutor.execute} first tries to start a new worker, and
 * only invokes the rejection handler when the pool is already at its maximum size. So the refusal
 * converts queueing into thread growth first, and into rejection handling once the pool has created
 * its maximum number of workers, whether or not they are busy: idle workers only take queued tasks.
 * With a {@code CallerRunsPolicy} pool, that last case runs the task code on whichever thread
 * called {@code execute} — for a batch refill, this may be a thread completing another element.
 *
 * <p>Refusal is opt-in, so the capacity means something: the default on {@link TaskOptions}/{@link
 * BatchOptions} is {@code rejectEnqueue=false}.
 *
 * @param <E> the type of elements held in this queue
 */
public class SubmissionAwareBlockingQueue<E> extends ForwardingBlockingQueue<E> {

    /**
     * Creates a queue with the supplied positive capacity.
     *
     * @param capacity the initial queue capacity
     * @throws IllegalArgumentException if {@code capacity} is not positive
     */
    public SubmissionAwareBlockingQueue(int capacity) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    @Override
    protected BlockingQueue<E> delegate() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Dynamically adjusts queue capacity.
     *
     * @param capacity the new positive capacity
     * @throws IllegalArgumentException if {@code capacity} is not positive
     */
    public void setCapacity(int capacity) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the current queue capacity.
     *
     * @return the positive queue capacity
     */
    public int capacity() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Refuses the element when the submitting unit sets {@code rejectEnqueue}; otherwise offers it
     * to the bounded queue, which still refuses it when full.
     */
    @Override
    public boolean offer(@Nullable E o) {
        throw new UnsupportedOperationException("sanitized API view");
    }
}
