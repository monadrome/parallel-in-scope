package io.github.monadrome.parallelinscope.assurance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Candidate CONTRACT-TDD-008, contract C-5.
 *
 * <p>Precondition: a ParRuntime with one registered default Par; an AWAIT_ALL group with a 30
 * second deadline.
 *
 * <p>Operation sequence: declare three members where the first fails and the other two return
 * values, then runAll.
 *
 * <p>Observation points: each member's result via resultOf(key), results(), termination(),
 * failedTaskName(), failedTaskResult(), valuesResult(), and orThrow().
 *
 * <p>Assertions: the failing member ends only itself; every other member is SUCCESS with its own
 * value; termination() is FAILED naming the first failed member in declaration order;
 * failedTaskResult() is that member's result; orThrow() throws its failure; valuesResult() is not
 * successful.
 *
 * <p>Uncertainty: none.
 */
public final class ContractTdd008GroupAwaitAllMemberFailureTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void failingMemberEndsOnlyItself() {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("exec-008"), executor)
                .defaultPar(ParId.of("exec-008"))
                .build()) {
            Par par = runtime.defaultPar();
            TaskKey<String> first = TaskKey.named("first-008");
            TaskKey<String> second = TaskKey.named("second-008");
            TaskKey<String> third = TaskKey.named("third-008");
            IllegalStateException boom = new IllegalStateException("CONTRACT-TDD-008");

            TaskGroupResult<Void> result = runtime.group("CONTRACT-TDD-008", Duration.ofSeconds(30))
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .par(first, par, () -> {
                        throw boom;
                    })
                    .par(second, par, () -> "two")
                    .par(third, par, () -> "three")
                    .runAll();

            assertThat(result.results()).containsOnlyKeys("first-008", "second-008", "third-008");
            assertThat(result.resultOf(first).termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
            assertThat(result.resultOf(first).failureCause().cause()).isSameAs(boom);
            assertThat(result.resultOf(second).termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
            assertThat(result.resultOf(second).termination().value()).isEqualTo("two");
            assertThat(result.resultOf(third).termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
            assertThat(result.resultOf(third).termination().value()).isEqualTo("three");

            assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
            assertThat(result.termination().failedTask()).isEqualTo("first-008");
            assertThat(result.failedTaskName()).isEqualTo("first-008");
            assertThat(result.failedTaskResult()).isPresent();
            assertThat(result.failedTaskResult().get()).isSameAs(result.resultOf(first));
            assertThatThrownBy(() -> {
                result.orThrow();
            }).isSameAs(boom);
            assertThat(result.valuesResult().successful()).isFalse();
            assertThatThrownBy(() -> {
                result.valuesOrThrow();
            }).isSameAs(boom);
        } finally {
            executor.shutdownNow();
        }
    }
}
