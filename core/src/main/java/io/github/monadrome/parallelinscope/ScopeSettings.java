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
    static final ScopeSettings DEFAULTS =
            new ScopeSettings(null, null, JoinPolicy.FAIL_FAST, ScopeBindings.INHERIT, false);

    final @Nullable Duration closeGrace;
    private final @Nullable ListenableFuture<?> cancellationSignal;
    final JoinPolicy joinPolicy;
    private final ScopeBindings bindings;
    private final boolean revokeOnClose;

    private ScopeSettings(
            @Nullable Duration closeGrace,
            @Nullable ListenableFuture<?> cancellationSignal,
            JoinPolicy joinPolicy,
            ScopeBindings bindings,
            boolean revokeOnClose) {
        this.closeGrace = closeGrace;
        this.cancellationSignal = cancellationSignal;
        this.joinPolicy = joinPolicy;
        this.bindings = bindings;
        this.revokeOnClose = revokeOnClose;
    }

    ScopeSettings closeGrace(Duration grace) {
        return new ScopeSettings(
                Validation.requireNonNegative(grace, "closeGrace"),
                cancellationSignal,
                joinPolicy,
                bindings,
                revokeOnClose);
    }

    ScopeSettings cancelOn(ListenableFuture<?> signal) {
        return new ScopeSettings(
                closeGrace, checkNotNull(signal, "signal cannot be null"), joinPolicy, bindings, revokeOnClose);
    }

    ScopeSettings joinPolicy(JoinPolicy policy) {
        return new ScopeSettings(
                closeGrace,
                cancellationSignal,
                checkNotNull(policy, "joinPolicy cannot be null"),
                bindings,
                revokeOnClose);
    }

    <T> ScopeSettings binding(ScopeLocal<T> key, T value) {
        return withBindings(bindings.binding(key, value));
    }

    ScopeSettings inheritAll() {
        return withBindings(bindings.inheritAll());
    }

    ScopeSettings inheritNone() {
        return withBindings(bindings.inheritNone());
    }

    ScopeSettings inheritOnly(ScopeLocal<?>... keys) {
        return withBindings(bindings.inheritOnly(keys));
    }

    ScopeSettings inheritExcept(ScopeLocal<?>... keys) {
        return withBindings(bindings.inheritExcept(keys));
    }

    ScopeSettings baseContext(ScopeContext context) {
        return withBindings(bindings.baseContext(context));
    }

    ScopeSettings revokeBindingsOnClose() {
        return new ScopeSettings(closeGrace, cancellationSignal, joinPolicy, bindings, true);
    }

    private ScopeSettings withBindings(ScopeBindings next) {
        return new ScopeSettings(closeGrace, cancellationSignal, joinPolicy, next, revokeOnClose);
    }

    BindingLifetime openBindings() {
        return revokeOnClose ? new BindingLifetime() : BindingLifetime.DEFAULT;
    }

    ActiveBindings resolveContext(ActiveBindings parent, BindingLifetime owner) {
        return bindings.resolveContext(parent, owner);
    }

    CancellationToken.@Nullable RequestCancellationLink admitCancellation(CancellationToken token) {
        return cancellationSignal == null ? null : token.cancelOn(cancellationSignal);
    }
}
