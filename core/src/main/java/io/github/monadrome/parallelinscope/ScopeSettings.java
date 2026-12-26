package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.errorprone.annotations.CheckReturnValue;
import java.time.Duration;
import org.jspecify.annotations.Nullable;

/**
 * Immutable settings shared by a group and a batch. The entry point owns the name and deadline.
 * Only the batch has a submission window. No request signal is subscribed until admission.
 */
@CheckReturnValue
final class ScopeSettings {
    static final ScopeSettings DEFAULTS = new ScopeSettings(null, null, JoinPolicy.FAIL_FAST, ScopeBindings.INHERIT);

    final @Nullable Duration closeGrace;
    private final @Nullable ListenableFuture<?> cancellationSignal;
    final JoinPolicy joinPolicy;
    private final ScopeBindings bindings;

    private ScopeSettings(
            @Nullable Duration closeGrace,
            @Nullable ListenableFuture<?> cancellationSignal,
            JoinPolicy joinPolicy,
            ScopeBindings bindings) {
        this.closeGrace = closeGrace;
        this.cancellationSignal = cancellationSignal;
        this.joinPolicy = joinPolicy;
        this.bindings = bindings;
    }

    ScopeSettings closeGrace(Duration grace) {
        return new ScopeSettings(
                Validation.requireNonNegative(grace, "closeGrace"), cancellationSignal, joinPolicy, bindings);
    }

    ScopeSettings cancelOn(ListenableFuture<?> signal) {
        return new ScopeSettings(closeGrace, checkNotNull(signal, "signal cannot be null"), joinPolicy, bindings);
    }

    ScopeSettings joinPolicy(JoinPolicy policy) {
        return new ScopeSettings(
                closeGrace, cancellationSignal, checkNotNull(policy, "joinPolicy cannot be null"), bindings);
    }

    <T> ScopeSettings where(ScopeLocal<T> key, T value) {
        return withBindings(bindings.where(key, value));
    }

    ScopeSettings without(ScopeLocal<?> key) {
        return withBindings(bindings.without(key));
    }

    ScopeSettings context(ScopeContext context) {
        return withBindings(ScopeBindings.replace(context));
    }

    ScopeSettings selectInputs(ScopeLocal<?>... keys) {
        return withBindings(bindings.selectInputs(keys));
    }

    private ScopeSettings withBindings(ScopeBindings next) {
        return new ScopeSettings(closeGrace, cancellationSignal, joinPolicy, next);
    }

    ScopeContext resolveContext(ScopeContext parent) {
        return bindings.resolve(parent);
    }

    CancellationToken.@Nullable RequestCancellationLink admitCancellation(CancellationToken token) {
        return cancellationSignal == null ? null : token.cancelOn(cancellationSignal);
    }
}
