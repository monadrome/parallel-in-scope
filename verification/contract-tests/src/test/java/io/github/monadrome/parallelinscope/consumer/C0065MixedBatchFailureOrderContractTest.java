package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.util.Arrays;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Both gates retain the first user failure while a later null success remains readable. */
@Tag("C-0065")
class C0065MixedBatchFailureOrderContractTest extends RaceAndBatchFixture {

    @Test
    void rc07BatchGatesSelectFirstInputFailureIncludingUserCancellationException() {
        withPar(par -> {
            CancellationException first = new CancellationException("from user function");
            IllegalStateException second = new IllegalStateException("second input");
            TaskBatchResult<Integer> batch = par.batch(options(2).joinPolicy(JoinPolicy.AWAIT_ALL))
                    .<Integer, Integer>map(Arrays.asList(0, 1, 2), x -> {
                        if (x == 0) {
                            throw first;
                        }
                        if (x == 1) {
                            throw second;
                        }
                        return null;
                    })
                    .runAll();

            assertSame(first, assertThrows(CancellationException.class, batch::orThrow));
            assertSame(first, assertThrows(CancellationException.class, batch::valuesOrThrow));
            assertEquals(
                    FailureCause.Kind.USER_CODE_FAILURE,
                    batch.results().get(0).failureCause().kind());
            assertSame(second, batch.results().get(1).throwable());
            assertTrue(batch.results().get(2).successful());
            assertNull(batch.results().get(2).valueOrThrow());
            assertEquals(Integer.valueOf(2), batch.terminationKindCounts().get(TaskTermination.Kind.FAILED));
            assertEquals(Integer.valueOf(1), batch.terminationKindCounts().get(TaskTermination.Kind.SUCCESS));
            assertEquals(3, batch.completions().size());
            TaskExitObservation<Integer> observation = batch.completions().get(2);
            if (observation != null) {
                assertTrue(observation.successful());
                assertNull(observation.result());
                assertNull(observation.failure());
            }
        });
    }
}
