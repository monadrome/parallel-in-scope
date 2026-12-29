package io.github.monadrome.parallelinscope;

import static org.junit.jupiter.api.Assertions.*;

final class SettlementPromise extends FailurePreservingFuture<Object> {
    @Override
    protected String pendingToString() {
        return "promise";
    }
}
