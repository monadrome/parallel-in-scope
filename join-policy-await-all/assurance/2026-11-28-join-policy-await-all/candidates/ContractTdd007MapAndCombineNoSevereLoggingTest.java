package io.github.monadrome.parallelinscope.assurance;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Candidate CONTRACT-TDD-007, contract C-4.
 *
 * <p>Precondition: a ParRuntime with one registered default Par; a java.util.logging root logger
 * to which a capturing handler can be attached and removed.
 *
 * <p>Operation sequence: attach a handler that records SEVERE records attributable to this
 * candidate, run an AWAIT_ALL mapAndCombine whose three elements all fail, then remove the handler.
 *
 * <p>Observation points: java.util.logging records published at SEVERE whose message or thrown
 * message contains CONTRACT-TDD-007.
 *
 * <p>Assertions: no such SEVERE record is produced while the several element failures settle.
 *
 * <p>Uncertainty: attribution relies on the batch name and throwable messages carrying the
 * candidate id, per the verifier's filtering guidance.
 */
public final class ContractTdd007MapAndCombineNoSevereLoggingTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void severalFailuresDoNotLogAtSevere() {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        Logger root = Logger.getLogger("");
        CopyOnWriteArrayList<LogRecord> severe = new CopyOnWriteArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() < Level.SEVERE.intValue()) {
                    return;
                }
                String message = String.valueOf(record.getMessage());
                Throwable thrown = record.getThrown();
                String thrownMessage = thrown == null ? "" : String.valueOf(thrown.getMessage());
                if (message.contains("CONTRACT-TDD-007") || thrownMessage.contains("CONTRACT-TDD-007")) {
                    severe.add(record);
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };

        try (ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("exec-007"), executor)
                .defaultPar(ParId.of("exec-007"))
                .build()) {
            Par par = runtime.defaultPar();
            root.addHandler(handler);
            try {
                BatchCombinedResult<Integer, Integer> result = par.mapAndCombine(
                        List.of(1, 2, 3),
                        element -> {
                            throw new IllegalStateException("CONTRACT-TDD-007 element " + element);
                        },
                        BatchOptions.timeout("CONTRACT-TDD-007", Duration.ofSeconds(30))
                                .joinPolicy(JoinPolicy.AWAIT_ALL),
                        par,
                        values -> {
                            throw new AssertionError("combiner must not run");
                        });
                assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
            } finally {
                root.removeHandler(handler);
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(severe).isEmpty();
    }
}
