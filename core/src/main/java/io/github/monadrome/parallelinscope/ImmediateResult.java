package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.base.Verify;
import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * A frozen success, failure, or cancellation, independent of execution and resource lifetime.
 *
 * <p>Success may contain null. Both failure and cancellation carry a {@link #throwable() throwable}.
 * Use {@link #termination()} or {@link #fold} to distinguish them. This shallowly immutable
 * container never waits, checks interruption, or changes the execution that produced it.
 *
 * @param <T> the successful value type
 */
public final class ImmediateResult<T> {
    private final TaskTermination<T> termination;
    private final @Nullable Throwable throwable;

    private ImmediateResult(TaskTermination<T> termination, @Nullable Throwable throwable) {
        this.termination = termination;
        this.throwable = throwable;
    }

    /**
     * Creates an already successful result, including a null value.
     *
     * @param <T> the successful value type
     * @param value the value to retain, possibly null
     * @return a success with no stored throwable
     */
    public static <T> ImmediateResult<T> succeeded(@Nullable T value) {
        return new ImmediateResult<>(TaskTermination.success(value), null);
    }

    /**
     * Creates a failed result preserving the original throwable in {@link #throwable()}.
     *
     * @param <T> the successful value type
     * @param cause the failure classification and original throwable
     * @return a failure exposing the same cause to transport adapters
     */
    public static <T> ImmediateResult<T> failed(FailureCause cause) {
        checkNotNull(cause, "cause cannot be null");
        return new ImmediateResult<>(TaskTermination.failed(cause), cause.cause());
    }

    /**
     * Creates a cancelled result preserving the supplied throwable for transport reads.
     *
     * @param <T> the successful value type
     * @param reason the logical reason for cancellation
     * @param failure the throwable exposed by value reads and future adapters
     * @return a cancellation carrying both the reason and the supplied throwable
     */
    public static <T> ImmediateResult<T> cancelled(CancellationReason reason, Throwable failure) {
        Throwable original = checkNotNull(failure, "failure cannot be null");
        return new ImmediateResult<>(
                TaskTermination.cancelled(checkNotNull(reason, "reason cannot be null")), original);
    }

    /**
     * Returns the immutable logical termination represented by this result.
     *
     * @return the task outcome used to select the matching {@link #fold} handler
     */
    public TaskTermination<T> termination() {
        return termination;
    }

    /**
     * Distinguishes user-code failures from submission rejections.
     *
     * @return the recorded failure, or {@code null} for success or cancellation
     */
    public @Nullable FailureCause failureCause() {
        return termination.failureCause();
    }

    /**
     * Identifies cancellation without inferring it from the type of {@link #throwable()}.
     *
     * @return the recorded reason, or {@code null} for success or failure
     */
    public @Nullable CancellationReason cancellationReason() {
        return termination.cancellationReason();
    }

    /**
     * Returns the stored throwable for failure or cancellation, or null on success.
     * Use {@link #failureCause()} to identify a failure and {@link #cancellationReason()}
     * to identify a cancellation.
     *
     * @return the original failure or cancellation throwable, or {@code null} on success
     */
    public @Nullable Throwable throwable() {
        return throwable;
    }

    /**
     * Whether the termination is {@link TaskTermination.Kind#SUCCESS}, matching {@link
     * TaskExitObservation#successful()}.
     *
     * @return {@code true} exactly when this result holds a value
     */
    public boolean successful() {
        return termination.kind() == TaskTermination.Kind.SUCCESS;
    }

    /**
     * Validates all three handlers, then calls only the one matching the task outcome.
     * An exception from that handler propagates to the caller.
     *
     * @param <R> the common handler result type
     * @param onSuccess receives the successful value, which may be null
     * @param onFailure receives the failure classification and its original cause
     * @param onCancelled receives the cancellation reason
     * @return the value produced by the matching handler
     * @throws NullPointerException if any handler is null, including an unused handler
     */
    public <R> R fold(
            Function<? super @Nullable T, ? extends R> onSuccess,
            Function<? super FailureCause, ? extends R> onFailure,
            Function<? super CancellationReason, ? extends R> onCancelled) {
        return termination.fold(onSuccess, onFailure, onCancelled);
    }

    /**
     * Reads the value immediately, or wraps the stored throwable without changing its identity.
     * The wrapper message uses only the throwable's class name to avoid calling its {@code toString()}.
     *
     * @return the successful value, possibly null
     * @throws ExecutionException with the stored throwable as its cause for every non-success outcome
     */
    public @Nullable T valueOrThrow() throws ExecutionException {
        if (throwable != null) {
            // The cause-only constructor invokes user-defined toString(), which can throw.
            throw new ExecutionException(throwable.getClass().getName(), throwable);
        }
        return termination.value();
    }

    /**
     * Returns a read-only, already-completed Guava adapter. Both {@code cancel} and
     * {@code isCancelled} always return false. Failure and cancellation both produce a failed
     * future with the stored {@link #throwable()} as the cause of {@link ExecutionException}.
     * The future loses the distinction between these outcomes. To preserve it, use
     * {@code Futures.immediateFuture(result)} to carry the entire {@code ImmediateResult}.
     * Both {@code get} methods read immediately and preserve the calling thread's interrupt flag.
     * The adapter represents result transport only; it does not wait for execution exit or runtime
     * quiescence. Listeners run through the consumer's executor, outside the completed business scope.
     * Its {@code toString()} renders the adapter's own identity in Guava's future envelope, with
     * the same value and failure redaction as this result's diagnostic.
     *
     * @return a completed future that transports both failure and cancellation as failures
     */
    public ListenableFuture<@Nullable T> asFuture() {
        ListenableFuture<@Nullable T> delegate = throwable == null
                ? Futures.immediateFuture(termination.value())
                : Futures.immediateFailedFuture(throwable);
        return new ForwardingListenableFuture.SimpleForwardingListenableFuture<@Nullable T>(delegate) {
            @Override
            public @Nullable T get() throws ExecutionException {
                return valueOrThrow();
            }

            @Override
            public @Nullable T get(long timeout, TimeUnit unit) throws ExecutionException {
                checkNotNull(unit, "unit cannot be null");
                return get();
            }

            /**
             * Renders this adapter in Guava's future envelope: its own identity hash and the
             * always-terminal {@code status=} branch of the transported result — never the
             * delegate's full value rendering.
             */
            @Override
            public String toString() {
                return "ImmediateResult.AsFuture@" + Integer.toHexString(System.identityHashCode(this)) + "[status="
                        + statusBranch() + ']';
            }
        };
    }

    /**
     * The terminal status branch shared by this result's transport view, mirroring Guava's done
     * branches: {@code SUCCESS} with the value's identity rendering, or {@code FAILURE} with the
     * cause's type only. Cancellation never occurs: the transport is settled at creation and its
     * {@code cancel} always returns false.
     */
    private String statusBranch() {
        return throwable == null
                ? "SUCCESS, result=[" + ResultObjects.render(termination.value(), this) + ']'
                : "FAILURE, cause=[" + ResultObjects.renderFailure(throwable, this) + ']';
    }

    /**
     * Returns a diagnostic string naming the termination branch. Success renders the value as
     * {@code ClassName@identityHash} or {@code null}. For both failure and cancellation,
     * the {@code failure=} field shows only the stored throwable's type, for example
     * {@code ImmediateResult[kind=FAILED, failure=java.lang.IllegalStateException]}.
     * Rendering never calls the value's or throwable's {@code toString()} or reads the throwable's
     * message. Use this format only for diagnostics. Results retain reference identity even
     * when their contents are equal.
     */
    @Override
    public String toString() {
        return throwable == null
                ? "ImmediateResult[kind=" + termination.kind() + ", value="
                        + ResultObjects.render(termination.value(), this) + ']'
                : "ImmediateResult[kind=" + termination.kind() + ", failure="
                        + ResultObjects.renderFailure(throwable, this) + ']';
    }

    /** Freezes a done task using its own pinned or recomputed termination. */
    static <T> ImmediateResult<T> fromTask(TaskFuture<T> task) {
        TaskTermination<T> termination =
                Verify.verifyNotNull(task.termination(), "task '%s' is still running", task.taskName());
        return fromTask(task, termination);
    }

    /** Freezes a done task using the enclosing scope's authoritative termination. */
    static <T> ImmediateResult<T> fromTask(TaskFuture<T> task, TaskTermination<T> termination) {
        switch (termination.kind()) {
            case SUCCESS:
                return new ImmediateResult<>(termination, null);
            case FAILED:
                return new ImmediateResult<>(
                        termination,
                        Verify.verifyNotNull(termination.failureCause()).cause());
            case CANCELLED:
                return new ImmediateResult<>(termination, cancellationFailure(task, termination));
            default:
                throw new AssertionError("unknown task termination kind: " + termination.kind());
        }
    }

    /**
     * The throwable stored for a cancellation-attributed task: the task's own cancellation
     * exception when the future failed with one, otherwise a {@link LeanCancellationException}
     * naming the cancellation reason and chaining the settled signal (none when the future holds a
     * value, which happens only after an {@link Checkpoints#onCancellation} abort ran).
     */
    private static Throwable cancellationFailure(TaskFuture<?> task, TaskTermination<?> termination) {
        Throwable settled;
        try {
            Futures.getDone(task);
            /* A value attributed as a cancellation: an onCancellation abort ran before the call
             * returned it, so the value is the closed resource's artifact, not the task's result. */
            return leanCancellation(task.taskName(), termination);
        } catch (ExecutionException failure) {
            settled = Verify.verifyNotNull(failure.getCause());
            if (settled instanceof CancellationException) {
                return settled;
            }
        } catch (CancellationException cancelled) {
            LeanCancellationException lean = leanCancellation(task.taskName(), termination);
            lean.initCause(cancelled);
            return lean;
        }
        LeanCancellationException lean = leanCancellation(task.taskName(), termination);
        lean.initCause(settled);
        return lean;
    }

    private static LeanCancellationException leanCancellation(String taskName, TaskTermination<?> termination) {
        CancellationReason reason =
                Verify.verifyNotNull(termination.cancellationReason(), "cancelled termination carries no reason");
        return new LeanCancellationException("task '" + taskName + "' ended with " + reason.kind());
    }
}
