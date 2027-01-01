package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Capture failure diagnostics by class, including records published on worker threads. */
final class FailureLog extends Handler implements AutoCloseable {
    private final List<Runnable> restorations = new ArrayList<>();
    private final ConcurrentLinkedQueue<LogRecord> captured = new ConcurrentLinkedQueue<>();

    FailureLog(Class<?>... sources) {
        for (Class<?> source : sources) {
            capture(source, Level.WARNING);
        }
    }

    FailureLog(Class<?> source, Level level) {
        capture(source, level);
    }

    private void capture(Class<?> source, Level level) {
        Logger logger = Logger.getLogger(source.getName());
        Level previousLevel = logger.getLevel();
        boolean previousParents = logger.getUseParentHandlers();
        restorations.add(() -> {
            logger.removeHandler(this);
            logger.setLevel(previousLevel);
            logger.setUseParentHandlers(previousParents);
        });
        logger.setUseParentHandlers(false);
        logger.setLevel(level);
        logger.addHandler(this);
    }

    @Override
    public void publish(LogRecord record) {
        captured.add(record);
    }

    List<LogRecord> records() {
        return List.copyOf(captured);
    }

    /** Check outside the logging callback, where the framework cannot catch the assertion. */
    List<String> messages() {
        List<String> messages = new ArrayList<>();
        for (LogRecord record : records()) {
            assertThat(record.getThrown()).isNull();
            Object[] parameters = record.getParameters();
            if (parameters != null) {
                assertThat(parameters).noneMatch(Throwable.class::isInstance);
            }
            messages.add(record.getMessage());
        }
        return messages;
    }

    @Override
    public void flush() {}

    @Override
    public void close() {
        for (int i = restorations.size() - 1; i >= 0; i--) {
            restorations.get(i).run();
        }
        restorations.clear();
    }
}
