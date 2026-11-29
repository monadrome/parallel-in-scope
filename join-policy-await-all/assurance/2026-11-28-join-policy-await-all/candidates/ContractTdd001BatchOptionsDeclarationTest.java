package io.github.monadrome.parallelinscope.assurance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.JoinPolicy;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.concurrent.TimeUnit;

/**
 * Candidate CONTRACT-TDD-001, contract C-1.
 *
 * <p>Precondition: none; the candidate exercises only BatchOptions factories and withers.
 *
 * <p>Operation sequence: build options with timeout and inheritTimeout, read their joinPolicy,
 * apply joinPolicy(AWAIT_ALL) and every other wither, then call joinPolicy(null).
 *
 * <p>Observation points: the returned option instances and their joinPolicy() accessor.
 *
 * <p>Assertions: timeout(...).joinPolicy() and inheritTimeout(...).joinPolicy() are FAIL_FAST;
 * joinPolicy(p) returns a copy whose joinPolicy() is p while the original instance keeps its
 * prior policy; every other wither preserves the policy; joinPolicy(null) throws
 * NullPointerException.
 *
 * <p>Uncertainty: none.
 */
public final class ContractTdd001BatchOptionsDeclarationTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void declaresPolicyWithoutMutatingTheOriginal() {
        BatchOptions base = BatchOptions.timeout("CONTRACT-TDD-001-base", Duration.ofSeconds(30));
        BatchOptions inherited = BatchOptions.inheritTimeout("CONTRACT-TDD-001-inherited");

        assertThat(base.joinPolicy()).isEqualTo(JoinPolicy.FAIL_FAST);
        assertThat(inherited.joinPolicy()).isEqualTo(JoinPolicy.FAIL_FAST);

        BatchOptions awaited = base.joinPolicy(JoinPolicy.AWAIT_ALL);
        assertThat(awaited.joinPolicy()).isEqualTo(JoinPolicy.AWAIT_ALL);
        assertThat(base.joinPolicy()).isEqualTo(JoinPolicy.FAIL_FAST);

        assertThat(awaited.parallelism(2).joinPolicy()).isEqualTo(JoinPolicy.AWAIT_ALL);
        assertThat(awaited.rejectEnqueue(true).joinPolicy()).isEqualTo(JoinPolicy.AWAIT_ALL);
        assertThat(awaited.closeGrace(Duration.ofSeconds(1)).joinPolicy()).isEqualTo(JoinPolicy.AWAIT_ALL);

        SettableFuture<Object> signal = SettableFuture.create();
        assertThat(awaited.cancelOn(signal).joinPolicy()).isEqualTo(JoinPolicy.AWAIT_ALL);

        assertThat(base.parallelism(2).joinPolicy()).isEqualTo(JoinPolicy.FAIL_FAST);
        assertThat(base.rejectEnqueue(true).joinPolicy()).isEqualTo(JoinPolicy.FAIL_FAST);
        assertThat(base.closeGrace(Duration.ZERO).joinPolicy()).isEqualTo(JoinPolicy.FAIL_FAST);
        assertThat(base.cancelOn(signal).joinPolicy()).isEqualTo(JoinPolicy.FAIL_FAST);

        assertThatThrownBy(() -> base.joinPolicy(null)).isInstanceOf(NullPointerException.class);
    }
}
