package io.github.monadrome.parallelinscope;

import com.google.common.util.concurrent.MoreExecutors;
import java.util.concurrent.ExecutorService;

final class RuntimeAdmissionFixture implements AutoCloseable {
    static final ParId FIRST = ParId.of("Aa");
    final ExecutorService direct = MoreExecutors.newDirectExecutorService();

    @Override
    public void close() {
        direct.shutdownNow();
    }
}
