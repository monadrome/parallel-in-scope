package io.github.monadrome.parallelinscope;

import static org.junit.jupiter.api.Assertions.assertNull;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

final class BatchAdmissionFixture {
    private BatchAdmissionFixture() {}

    static final ParId ID = ParId.of("worker");
    static final Duration LIMIT = Duration.ofSeconds(15);
    static final ImmutableList<Integer> INPUT = ImmutableList.of(0, 1, 2);

    enum Terminal {
        ALL,
        COMBINE,
        RACE;

        ScopeTermination run(Par par, MappedBatch<Integer> mapped, AtomicInteger calls) {
            if (this == COMBINE) {
                return mapped.combine(par, values -> calls.incrementAndGet())
                        .runAll()
                        .termination();
            } else if (this == RACE) {
                return mapped.raceK(1).termination();
            } else {
                return mapped.runAll().termination();
            }
        }
    }

    static final class CountingExecutor extends ForwardingExecutorService {
        private final ExecutorService direct = MoreExecutors.newDirectExecutorService();
        int handoffs;

        @Override
        protected ExecutorService delegate() {
            return direct;
        }

        @Override
        public void execute(Runnable command) {
            handoffs++;
            command.run();
        }
    }

    static void assertRequestDetached(Runnable listener, String input) throws ReflectiveOperationException {
        Class<?> holder = CancellationToken.RequestCancellationLink.class;
        for (Field field : listener.getClass().getDeclaredFields()) {
            if (holder.isAssignableFrom(field.getType())) {
                field.setAccessible(true);
                Field action = holder.getDeclaredField("cancellationAction");
                action.setAccessible(true);
                AtomicReference<?> reference = (AtomicReference<?>) action.get(field.get(listener));
                assertNull(reference.get(), input);
                return;
            }
        }
        throw new AssertionError("missing cancellation holder for " + input);
    }
}
