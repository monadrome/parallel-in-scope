package demo.advanced;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ScopeTermination;
import java.util.Arrays;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

class ExecutorDependencyDemoTest {
    @Test
    void theSameSelfDependencyAccompaniesDifferentOutcomes() {
        ExecutorDependencyDemo.Observation direct = ExecutorDependencyDemo.observe(
                MoreExecutors.newDirectExecutorService(), ExecutorDependencyDemo.CHILD_TIMEOUT);
        ExecutorDependencyDemo.Observation one =
                ExecutorDependencyDemo.observe(Executors.newFixedThreadPool(1), ExecutorDependencyDemo.QUEUED_TIMEOUT);
        ExecutorDependencyDemo.Observation two =
                ExecutorDependencyDemo.observe(Executors.newFixedThreadPool(2), ExecutorDependencyDemo.CHILD_TIMEOUT);

        assertThat(direct.child.valuesOrThrow()).containsExactly(2);
        assertThat(one.child.termination().kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
        assertThat(one.child.termination().cancellationReason().kind())
                .isEqualTo(CancellationReason.Kind.DEADLINE_EXCEEDED);
        assertThat(one.child.completions())
                .singleElement()
                .satisfies(exit -> assertThat(exit.startTimeNanos()).isZero());
        assertThat(two.child.valuesOrThrow()).containsExactly(2);
        for (ExecutorDependencyDemo.Observation observation : Arrays.asList(direct, one, two)) {
            assertThat(observation.report.dependencies()).singleElement().satisfies(edge -> {
                assertThat(edge.from()).containsExactly(ParId.of("A"));
                assertThat(edge.to()).containsExactly(ParId.of("A"));
            });
            assertThat(observation.report.cyclicComponents()).hasSize(1);
        }
    }
}
