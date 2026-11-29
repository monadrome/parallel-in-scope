package io.github.monadrome.parallelinscope.assurance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.monadrome.parallelinscope.GroupStart;
import io.github.monadrome.parallelinscope.GroupStep;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Candidate CONTRACT-TDD-002, contract C-1.
 *
 * <p>Precondition: a ParRuntime with one registered default Par.
 *
 * <p>Operation sequence: open a group, call joinPolicy(null), then joinPolicy(AWAIT_ALL),
 * declare a member, call joinPolicy on the stale GroupStart reference, and finally call
 * joinPolicy on a fresh draft from another thread.
 *
 * <p>Observation points: exceptions thrown by each joinPolicy call and the stage identity.
 *
 * <p>Assertions: joinPolicy(null) throws NullPointerException; joinPolicy(AWAIT_ALL) returns the
 * same stage; a joinPolicy call on a stale reference throws IllegalStateException; a joinPolicy
 * call from another thread throws IllegalStateException.
 *
 * <p>Uncertainty: the cross-thread check is asserted as a thrown IllegalStateException, which the
 * GroupStart Javadoc states is the thread-confinement violation behavior.
 */
public final class ContractTdd002GroupStartDeclarationTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void enforcesDeclarationRulesForGroupJoinPolicy() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("exec-002"), executor)
                .defaultPar(ParId.of("exec-002"))
                .build()) {
            Par par = runtime.defaultPar();

            GroupStart fresh = runtime.group("CONTRACT-TDD-002", Duration.ofSeconds(30));
            assertThatThrownBy(() -> fresh.joinPolicy(null)).isInstanceOf(NullPointerException.class);
            assertThat(fresh.joinPolicy(JoinPolicy.AWAIT_ALL)).isSameAs(fresh);

            GroupStep advanced = fresh.par(TaskKey.named("member-002"), par, () -> "value");
            assertThat(advanced).isNotNull();
            assertThatThrownBy(() -> fresh.joinPolicy(JoinPolicy.AWAIT_ALL))
                    .isInstanceOf(IllegalStateException.class);

            GroupStart other = runtime.group("CONTRACT-TDD-002-other", Duration.ofSeconds(30));
            AtomicReference<Throwable> thrown = new AtomicReference<>();
            Thread crossThread = new Thread(
                    () -> {
                        try {
                            other.joinPolicy(JoinPolicy.AWAIT_ALL);
                        } catch (Throwable t) {
                            thrown.set(t);
                        }
                    },
                    "contract-tdd-002-cross-thread");
            crossThread.start();
            crossThread.join(10_000L);
            assertThat(crossThread.isAlive()).isFalse();
            assertThat(thrown.get()).isInstanceOf(IllegalStateException.class);
        } finally {
            executor.shutdownNow();
        }
    }
}
