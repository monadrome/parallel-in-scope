package io.github.monadrome.parallelinscope.consumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * An inline child obeys the enclosing deadline and gives the outer scope its bindings back on success and
 * failure.
 */
@Tag("C-0034")
class C0034InlineChildContextContractTest extends ExecutionContextFixture {

    @Test
    void inlineChildRestoresOuterScopeAfterSuccessAndFailure() throws Exception {
        Duration shortBudget = Duration.ofSeconds(20);
        try (ParRuntime rt = runtime(worker, direct)) {
            rt.defaultPar()
                    .map(
                            List.of(1),
                            ignored -> {
                                Thread outer = Thread.currentThread();
                                context.set(new StringBuilder("outer"));
                                for (boolean fail : List.of(false, true)) {
                                    IllegalArgumentException failure = new IllegalArgumentException("child");
                                    var child = rt.par(INLINE)
                                            .map(
                                                    List.of(1),
                                                    i -> {
                                                        assertThat(Thread.currentThread())
                                                                .isSameAs(outer);
                                                        assertThat(Checkpoints.remaining()
                                                                        .orElseThrow())
                                                                .isBetween(Duration.ZERO, shortBudget);
                                                        assertThat(stamp(i)).isEqualTo("outer1");
                                                        if (fail) {
                                                            throw failure;
                                                        }
                                                        return i;
                                                    },
                                                    BatchOptions.timeout("child", shortBudget));
                                    if (fail) {
                                        userFailure(
                                                child.results().get(0),
                                                child.completions().get(0),
                                                failure);
                                    } else {
                                        assertThat(child.valuesOrThrow()).containsExactly(1);
                                    }
                                    assertThat(context.get().toString()).isEqualTo("outer");
                                    assertThat(Checkpoints.remaining().orElseThrow())
                                            .isGreaterThan(shortBudget);
                                }
                                Duration before = Checkpoints.remaining().orElseThrow();
                                var capped = rt.par(INLINE)
                                        .map(
                                                List.of(1),
                                                i -> Checkpoints.remaining().orElseThrow(),
                                                BatchOptions.timeout("longer", BUDGET.multipliedBy(2)));
                                assertThat(capped.valuesOrThrow().get(0)).isBetween(Duration.ZERO, before);
                                return true;
                            },
                            options(1))
                    .orThrow();
            assertThat(worker.submit(Checkpoints::remaining).get(WAIT, SECONDS)).isEmpty();
        }
    }
}
