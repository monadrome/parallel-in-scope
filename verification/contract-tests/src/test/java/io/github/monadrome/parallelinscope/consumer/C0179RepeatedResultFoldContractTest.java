package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0179")
class C0179RepeatedResultFoldContractTest {
    private static String throwingDispatch(
            ImmediateResult<String> result, int selected, RuntimeException boom, int[] calls) {
        return result.fold(
                value -> {
                    calls[0]++;
                    if (selected == 0) throw boom;
                    return "s";
                },
                failure -> {
                    int branch = failure.userCodeFailure() ? 1 : 2;
                    calls[branch]++;
                    if (selected == branch) throw boom;
                    return "f";
                },
                reason -> {
                    calls[3]++;
                    if (selected == 3) throw boom;
                    return "c";
                });
    }

    @Test
    void aSecondFoldDeliversTheSameCategoryToTheThrowingHandler() {
        List<ImmediateResult<String>> cases = List.of(
                ImmediateResult.succeeded("value"),
                ImmediateResult.succeeded(null),
                ImmediateResult.failed(FailureCause.userCodeFailure(new Exception("user"))),
                ImmediateResult.failed(FailureCause.submissionRejected(new Exception("rejected"))),
                ImmediateResult.cancelled(CancellationReason.cancelledByCaller(), new Exception("cancel")));
        int[] selectedBranches = {0, 0, 1, 2, 3};

        for (int i = 0; i < cases.size(); i++) {
            int[] calls = new int[4];
            int[] observedKind = {-1};
            Object[] observedValue = {new Object()};
            String answer = cases.get(i)
                    .fold(
                            value -> {
                                calls[0]++;
                                observedKind[0] = 0;
                                observedValue[0] = value;
                                return "success";
                            },
                            failure -> {
                                int branch = failure.userCodeFailure() ? 1 : 2;
                                calls[branch]++;
                                observedKind[0] = branch;
                                return "failure";
                            },
                            reason -> {
                                calls[3]++;
                                observedKind[0] = 3;
                                return "cancelled";
                            });
            assertEquals(selectedBranches[i], observedKind[0]);
            assertEquals(1, calls[selectedBranches[i]]);
            for (int j = 0; j < calls.length; j++) {
                if (j != selectedBranches[i]) assertEquals(0, calls[j]);
            }
            if (i == 0) assertEquals("value", observedValue[0]);
            if (i == 1) assertNull(observedValue[0]);
            assertNotNull(answer);

            int[] thrownCalls = new int[4];
            RuntimeException boom = new RuntimeException("handler");
            int selected = selectedBranches[i];
            ImmediateResult<String> current = cases.get(i);
            assertThatThrownBy(() -> throwingDispatch(current, selected, boom, thrownCalls))
                    .isSameAs(boom);
            assertEquals(1, thrownCalls[selected]);
            for (int j = 0; j < thrownCalls.length; j++) {
                if (j != selected) assertEquals(0, thrownCalls[j]);
            }
        }
    }
}
