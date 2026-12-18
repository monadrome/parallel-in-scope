package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** After a mapper fails and a refill throws an error, both frozen failure views select the original mapper failure. */
@Tag("C-0076")
class C0076MapperBeforeRefillErrorContractTest extends SingleRefusalFixture {

    @Test
    void rc03EarlierMapperFailureRemainsPrimaryAfterRefillRejection() throws Exception {
        RejectOnce worker = new RejectOnce(1, false);
        IllegalStateException mapperFailure = new IllegalStateException("first mapper");
        List<Integer> mapped = Collections.synchronizedList(new ArrayList<>());
        TaskBatchResult<Integer> batch = map(worker, JoinPolicy.AWAIT_ALL, 3, i -> {
            mapped.add(i);
            throw mapperFailure;
        });

        assertEquals(Collections.singletonList(0), mapped);
        assertEquals(3, batch.results().size());
        ImmediateResult<Integer> first = batch.results().get(0);
        assertEquals(TaskTermination.Kind.FAILED, first.termination().kind());
        assertEquals(FailureCause.Kind.USER_CODE_FAILURE, first.failureCause().kind());
        assertSame(mapperFailure, first.failureCause().cause());
        assertRejectedPosition(batch, 1, worker.handoff);
        assertRejectedPosition(batch, 2, worker.handoff);
        assertEquals(ScopeTermination.Kind.FAILED, batch.termination().kind());
        assertSame(mapperFailure, batch.termination().failureCause().cause());
        assertSame(mapperFailure, batch.failedTaskResult().get().failureCause().cause());
    }
}
