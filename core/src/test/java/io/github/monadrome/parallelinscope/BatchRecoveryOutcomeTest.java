package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mockStatic;

import com.google.common.util.concurrent.Futures;
import java.util.List;
import org.junit.jupiter.api.Test;

class BatchRecoveryOutcomeTest {
    @Test
    void aBrokenSettlementPinSkipsTheCombineAndReachesTheCaller() throws Exception {
        var failure = new IllegalStateException("classification failed");
        try (var fixture = new BatchCombineFixture()) {
            fixture.mapper.action = command -> {
                var mapper = (ExecutionPhaseHintFuture<?>) command;
                var observation = verifyNotNull(mapper.observation()).view();
                // Let the observation publish successfully. Only the later pin reads a broken classification.
                try (var ignored = mockStatic(TokenOutcomes.class, call -> {
                    if (call.getArgument(1) == mapper && observation.isDone()) {
                        throw failure;
                    }
                    return call.callRealMethod();
                })) {
                    command.run();
                }
                // A missed cancellation must fail the assertion instead of stranding the manual clock.
                fixture.clock.advance(BatchCombineFixture.LIMIT);
            };
            var batch = fixture.map
                    .batch("combine", BatchCombineFixture.LIMIT)
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .map(List.of(7), value -> value)
                    .combine(fixture.combine, List::size);

            assertThatThrownBy(batch::runAll)
                    .isInstanceOf(AssertionError.class)
                    .cause()
                    .isSameAs(failure);

            var mapper = (ExecutionPhaseHintFuture<?>) fixture.mapper.commands.get(0);
            var observation = verifyNotNull(mapper.observation());
            assertThat(verifyNotNull(Futures.getDone(observation.view())).successful())
                    .isTrue();
            assertThat(fixture.combiner.commands).isEmpty();
            assertThat(verifyNotNull(observation.cancellationToken()).state())
                    .isEqualTo(CancellationToken.State.FAIL_FAST);
        }
    }
}
