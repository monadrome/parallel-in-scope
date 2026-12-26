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
        declaration = null;
        return value;
    }

    final void replace(D value) {
        declaration = value;
    }

    static final class Start extends BatchDraft<BatchOptions> implements BatchStart {
        private final Par par;

        Start(Par par, BatchOptions options) {
            super(options);
            this.par = par;
        }

        @Override
        public Start parallelism(int limit) {
            replace(current().parallelism(limit));
            return this;
        }

        @Override
        public Start closeGrace(Duration grace) {
            replace(current().closeGrace(grace));
            return this;
        }

        @Override
        public Start cancelOn(ListenableFuture<?> signal) {
            replace(current().cancelOn(signal));
            return this;
        }

        @Override
        public Start joinPolicy(JoinPolicy policy) {
            replace(current().joinPolicy(policy));
            return this;
        }

        @Override
        public <T> Start where(ScopeLocal<T> key, T value) {
            replace(current().where(key, value));
            return this;
        }

        @Override
        public Start context(ScopeContext context) {
            replace(current().context(context));
            return this;
        }

        @Override
        public <T, R> MappedBatch<R> map(
                @Nullable Collection<T> elements, Function<? super T, ? extends @Nullable R> function) {
            current();
            checkNotNull(function, "function cannot be null");
            return new Mapped<>(new Mapping<>(par, take(), elements, function));
        }
    }

    private static final class Mapping<T, R> {
        final Par par;
        final BatchOptions options;
        final @Nullable Collection<T> elements;
        final Function<? super T, ? extends @Nullable R> function;

        Mapping(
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
            return mapping.par.runBatch(mapping.elements, mapping.function, mapping.options);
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
            take();
            return new Combined<>(() -> mapping.par.runCombinedBatch(
                    mapping.elements, mapping.function, mapping.options, combinePar, combiner));
        }

        @Override
        public BatchRaceResult<R> raceK(int k) {
            Mapping<T, R> mapping = current();
            checkArgument(k > 0, "k must be positive: %s", k);
            checkArgument(
                    mapping.options.joinPolicy() != JoinPolicy.AWAIT_ALL,
                    "raceK decides on its own rule; remove joinPolicy(AWAIT_ALL)");
            take();
            return mapping.par.runRace(k, mapping.elements, mapping.function, mapping.options);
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
