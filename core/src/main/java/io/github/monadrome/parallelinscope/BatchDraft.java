package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;

import com.google.common.util.concurrent.ListenableFuture;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Each stage owns the data needed for the next step. Advancing detaches it, so a saved earlier
 * stage cannot replay a run or keep the input collection and request closures alive.
 */
abstract class BatchDraft<D> {
    private final Thread owner = Thread.currentThread();
    private @Nullable D declaration;

    private BatchDraft(D declaration) {
        this.declaration = declaration;
    }

    final D current() {
        checkState(Thread.currentThread() == owner, "use the batch on its creating thread");
        D value = declaration;
        checkState(value != null, "this batch stage was already advanced or executed");
        return value;
    }

    final D take() {
        D value = current();
        detach();
        return value;
    }

    /** Called after current() has checked the owner and liveness, and validation succeeded. */
    final void detach() {
        declaration = null;
    }

    /** The new value must be derived from current() on the live stage's owner thread. */
    final void replace(D value) {
        declaration = value;
    }

    static final class Start extends BatchDraft<BatchOptions> implements BatchStart {
        private final Par par;

        Start(Par par, BatchOptions options) {
            super(options);
            this.par = par;
        }

        private Start update(BatchOptions options) {
            replace(options);
            return this;
        }

        @Override
        public Start parallelism(int limit) {
            return update(current().parallelism(limit));
        }

        @Override
        public Start closeGrace(Duration grace) {
            return update(current().closeGrace(grace));
        }

        @Override
        public Start cancelOn(ListenableFuture<?> signal) {
            return update(current().cancelOn(signal));
        }

        @Override
        public Start joinPolicy(JoinPolicy policy) {
            return update(current().joinPolicy(policy));
        }

        @Override
        public <T> Start binding(ScopeLocal<T> key, T value) {
            return update(current().binding(key, value));
        }

        @Override
        public Start inheritAll() {
            return update(current().inheritAll());
        }

        @Override
        public Start inheritNone() {
            return update(current().inheritNone());
        }

        @Override
        public Start inheritOnly(ScopeLocal<?>... keys) {
            return update(current().inheritOnly(keys));
        }

        @Override
        public Start inheritExcept(ScopeLocal<?>... keys) {
            return update(current().inheritExcept(keys));
        }

        @Override
        public Start baseContext(ScopeContext context) {
            return update(current().baseContext(context));
        }

        @Override
        public Start revokeBindingsOnClose() {
            return update(current().revokeBindingsOnClose());
        }

        @Override
        public <T, R> MappedBatch<R> map(
                @Nullable Collection<T> elements, Function<? super T, ? extends @Nullable R> function) {
            BatchOptions options = current();
            checkNotNull(function, "function cannot be null");
            detach();
            return new Mapped<>(new Mapping<>(par, options, elements, function));
        }
    }

    static final class Mapping<T, R> {
        final Par par;
        final BatchOptions options;
        final @Nullable Collection<T> elements;
        final Function<? super T, ? extends @Nullable R> function;

        private Mapping(
                Par par,
                BatchOptions options,
                @Nullable Collection<T> elements,
                Function<? super T, ? extends @Nullable R> function) {
            this.par = par;
            this.options = options;
            this.elements = elements;
            this.function = function;
        }
    }

    private static final class Mapped<T, R> extends BatchDraft<Mapping<T, R>> implements MappedBatch<R> {
        Mapped(Mapping<T, R> mapping) {
            super(mapping);
        }

        @Override
        public TaskBatchResult<R> runAll() {
            Mapping<T, R> mapping = take();
            return mapping.par.runBatch(mapping);
        }

        @Override
        public <C> CombinedBatch<R, C> combine(Par combinePar, Combiner<List<@Nullable R>, C> combiner) {
            Mapping<T, R> mapping = current();
            checkNotNull(combinePar, "combinePar cannot be null");
            checkNotNull(combiner, "combiner cannot be null");
            checkArgument(
                    combinePar.runtime() == mapping.par.runtime(),
                    "combinePar '%s' belongs to a different ParRuntime",
                    combinePar.id());
            detach();
            return new Combined<>(() -> mapping.par.runCombinedBatch(mapping, combinePar, combiner));
        }

        @Override
        public BatchRaceResult<R> raceK(int k) {
            Mapping<T, R> mapping = current();
            checkArgument(k > 0, "k must be positive: %s", k);
            checkArgument(
                    mapping.options.joinPolicy() != JoinPolicy.AWAIT_ALL,
                    "raceK decides on its own rule; remove joinPolicy(AWAIT_ALL)");
            detach();
            return mapping.par.runRace(k, mapping);
        }
    }

    private static final class Combined<R, C> extends BatchDraft<Supplier<BatchCombinedResult<R, C>>>
            implements CombinedBatch<R, C> {
        Combined(Supplier<BatchCombinedResult<R, C>> run) {
            super(run);
        }

        @Override
        public BatchCombinedResult<R, C> runAll() {
            return take().get();
        }
    }
}
