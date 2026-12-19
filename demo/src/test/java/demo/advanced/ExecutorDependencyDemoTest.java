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
        ExecutorDependencyDemo.Observation direct =
                ExecutorDependencyDemo.observe(MoreExecutors.newDirectExecutorService());
        ExecutorDependencyDemo.Observation one = ExecutorDependencyDemo.observe(Executors.newFixedThreadPool(1));
        ExecutorDependencyDemo.Observation two = ExecutorDependencyDemo.observe(Executors.newFixedThreadPool(2));

        assertThat(direct.child.kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
        assertThat(one.child.kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
        assertThat(one.child.cancellationReason().kind()).isEqualTo(CancellationReason.Kind.DEADLINE_EXCEEDED);
        assertThat(two.child.kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
        for (ExecutorDependencyDemo.Observation observation : Arrays.asList(direct, one, two)) {
            assertThat(observation.report.dependencies()).singleElement().satisfies(edge -> {
                assertThat(edge.from()).containsExactly(ParId.of("A"));
                assertThat(edge.to()).containsExactly(ParId.of("A"));
            });
            assertThat(observation.report.cyclicComponents()).hasSize(1);
        }
    }
}
