package io.github.monadrome.parallelinscope;

import java.util.concurrent.CancellationException;

/**
 * Cancellation exception that omits its stack trace to reduce cancellation overhead.
 */
public class LeanCancellationException extends CancellationException {

    /**
     * Creates a cancellation exception without retaining a stack trace.
     *
     * @param message the detail message
     */
    public LeanCancellationException(String message) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    @Override
    public synchronized Throwable fillInStackTrace() {
        throw new UnsupportedOperationException("sanitized API view");
    }
}
