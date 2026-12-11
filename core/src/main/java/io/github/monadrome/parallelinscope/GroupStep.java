package io.github.monadrome.parallelinscope;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListenableScheduledFuture;
import com.google.errorprone.annotations.CheckReturnValue;
import com.google.errorprone.annotations.DoNotCall;
import java.util.concurrent.Callable;

/**
 * Middle stage of a one-shot task-group declaration.
 *
 * <p>Member values are read through the declaration keys in {@link GroupValues}. The stage does
 * not carry an aggregate member-value type, so adding or reordering members does not change the public
 * type of the chain. The same one-shot, single-threaded, stage-checked contract as {@link
 * GroupStart} applies.
 */
@CheckReturnValue
public interface GroupStep {

    /**
     * Declares another member using the key's name and type; the exact key object addresses its
     * value in the frozen result.
     *
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if the name is duplicated or the Par belongs to another runtime
     * @throws IllegalStateException if this stage is stale or used from another thread
     * @param <T> member result type
     * @param key declaration key
     * @param par executor binding
     * @param taskCode member execution
     * @return the next declaration stage
     */
    <T> GroupStep par(TaskKey<T> key, Par par, Callable<? extends T> taskCode);

    /**
     * Declares another member with explicit task options. The options are captured at declaration
     * time and applied when {@link #runAll()} admits the group.
     *
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if the name is duplicated or the Par belongs to another runtime
     * @throws IllegalStateException if this stage is stale or used from another thread
     * @param <T> member result type
     * @param key declaration key
     * @param par executor binding
     * @param options member options
     * @param taskCode member execution
     * @return the next declaration stage
     */
    <T> GroupStep par(TaskKey<T> key, Par par, TaskOptions options, Callable<? extends T> taskCode);

    /**
     * Declares another member as an adopted future. The group owns and cancels the source from
     * {@code runAll()} onward; it does not submit work for this member. The source must represent
     * one finite operation. A {@link java.util.concurrent.RunnableScheduledFuture} whose {@code
     * isPeriodic()} returns {@code true} is rejected before it is registered, leaving this draft and
     * the source untouched. A non-periodic scheduled future remains supported through this overload.
     * Other wrappers can hide periodicity, so do not adopt a periodic scheduled future through any
     * {@code ListenableFuture}-typed reference: successful ticks never settle the member, so {@code
     * runAll()} waits until the group deadline and then cancels the loop.
     *
     * <p>The source must deliver the group's completion listener. If an earlier listener throws
     * an {@link Error} and stops delivery, the group can time out after the source succeeds.
     *
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if the name is duplicated or the source is already adopted
     * @throws UnsupportedOperationException if the source is a periodic {@code
     *     RunnableScheduledFuture}
     * @throws IllegalStateException if this stage is stale or used from another thread
     * @param <T> member result type
     * @param key declaration key
     * @param source future whose result becomes the member value
     * @return the next declaration stage
     */
    <T> GroupStep adopt(TaskKey<T> key, ListenableFuture<? extends T> source);

    /**
     * Rejects a source whose static type is {@link ListenableScheduledFuture}. One-shot and periodic
     * scheduled futures both select this overload. To adopt a one-shot scheduled result, refer to it
     * as a {@code ListenableFuture} and use {@link #adopt(TaskKey, ListenableFuture)}.
     *
     * <p>Periodic scheduled futures must not be adopted: successful ticks never settle the member,
     * so an otherwise successful group waits until its deadline and then cancels the loop. Keep the
     * scheduler application-owned and structure each tick as its own group instead.
     *
     * <p>Error Prone reports calls to this method through {@link DoNotCall}. Without Error Prone, a
     * call always throws without inspecting arguments, the calling thread, or the draft stage,
     * and leaves the source caller-owned.
     *
     * @deprecated This overload must not be called. Use a {@code ListenableFuture}-typed reference
     *     only for a one-shot source; keep periodic work outside the group.
     * @throws UnsupportedOperationException always
     * @param <T> member result type declared by the key
     * @param key declaration key
     * @param source rejected scheduled source
     */
    @Deprecated
    @DoNotCall(
            "scheduled sources are rejected; use a ListenableFuture reference only for a one-shot source; keep periodic work outside the group")
    <T> GroupStep adopt(TaskKey<T> key, ListenableScheduledFuture<? extends T> source);

    /**
     * Declares another member as an adopted future with producer attribution for executor-wait
     * diagnostics. The source must satisfy the same finite-operation and listener-delivery requirements as {@link #adopt(TaskKey,
     * ListenableFuture)}; in particular, periodic scheduled futures must not be adopted.
     *
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if the name is duplicated, the source is already adopted, or
     *     the producer belongs to another runtime
     * @throws UnsupportedOperationException if the source is a periodic {@code
     *     RunnableScheduledFuture}
     * @throws IllegalStateException if this stage is stale or used from another thread
     * @param <T> member result type
     * @param key declaration key
     * @param producer executor attribution for the adopted source
     * @param source future whose result becomes the member value
     * @return the next declaration stage
     */
    <T> GroupStep adopt(TaskKey<T> key, Par producer, ListenableFuture<? extends T> source);

    /**
     * Rejects a scheduled source with producer attribution. See {@link #adopt(TaskKey,
     * ListenableScheduledFuture)} for the one-shot migration and the prohibition on periodic sources.
     * This overload likewise always throws without inspecting arguments, the calling thread, or the
     * draft stage, and leaves the source caller-owned.
     *
     * @deprecated This overload must not be called. Use a {@code ListenableFuture}-typed reference
     *     only for a one-shot source; keep periodic work outside the group.
     * @throws UnsupportedOperationException always
     * @param <T> member result type declared by the key
     * @param key declaration key
     * @param producer rejected producer attribution
     * @param source rejected scheduled source
     */
    @Deprecated
    @DoNotCall(
            "scheduled sources are rejected; use a ListenableFuture reference only for a one-shot source; keep periodic work outside the group")
    <T> GroupStep adopt(TaskKey<T> key, Par producer, ListenableScheduledFuture<? extends T> source);

    /**
     * Declares the terminal combine over the non-null keyed member-value snapshot. The snapshot is
     * available only after every ordinary member succeeds; successful member values may be null.
     *
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if the name is duplicated or the Par belongs to another runtime
     * @throws IllegalStateException if this stage is stale or used from another thread
     * @param <R> terminal result type
     * @param key terminal declaration key
     * @param par executor binding
     * @param combiner terminal computation over member values
     * @return the terminal declaration stage
     */
    <R> CombinedGroupStep<R> combine(TaskKey<R> key, Par par, Combiner<GroupValues, ? extends R> combiner);

    /**
     * Declares the keyed terminal combine with explicit task options. The terminal uses the same
     * deadline, cancellation, context, and executor-binding rules as a member.
     *
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if the name is duplicated or the Par belongs to another runtime
     * @throws IllegalStateException if this stage is stale or used from another thread
     * @param <R> terminal result type
     * @param key terminal declaration key
     * @param par executor binding
     * @param options terminal options
     * @param combiner terminal computation over member values
     * @return the terminal declaration stage
     */
    <R> CombinedGroupStep<R> combine(
            TaskKey<R> key, Par par, TaskOptions options, Combiner<GroupValues, ? extends R> combiner);

    /**
     * Alias for {@link #combine(TaskKey, Par, Combiner)} that names the keyed input explicitly.
     *
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if the name is duplicated or the Par belongs to another runtime
     * @throws IllegalStateException if this stage is stale or used from another thread
     * @param <R> terminal result type
     * @param key terminal declaration key
     * @param par executor binding
     * @param combiner terminal computation over member values
     * @return the terminal declaration stage
     */
    <R> CombinedGroupStep<R> combineValues(TaskKey<R> key, Par par, Combiner<GroupValues, ? extends R> combiner);

    /**
     * Alias for {@link #combine(TaskKey, Par, TaskOptions, Combiner)} with explicit options.
     *
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if the name is duplicated or the Par belongs to another runtime
     * @throws IllegalStateException if this stage is stale or used from another thread
     * @param <R> terminal result type
     * @param key terminal declaration key
     * @param par executor binding
     * @param options terminal options
     * @param combiner terminal computation over member values
     * @return the terminal declaration stage
     */
    <R> CombinedGroupStep<R> combineValues(
            TaskKey<R> key, Par par, TaskOptions options, Combiner<GroupValues, ? extends R> combiner);

    /**
     * Executes the group and returns frozen results after convergence and bounded cleanup. Waiting is
     * uninterruptible and restores the caller's interrupt flag; failures are returned as outcome data.
     *
     * @throws IllegalArgumentException if the group inherits a deadline and submission has no enclosing scoped task
     * @throws IllegalStateException if this stage is stale, used from another thread, or the runtime is closed
     */
    TaskGroupResult<Void> runAll();
}
