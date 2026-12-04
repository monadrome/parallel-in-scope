package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0013")
class C0013OutsideRegistrationAndNullAbortContractTest {

    @Test
    void outsideRegistrationAndNullAbort() {
        AtomicInteger closes = new AtomicInteger();
        Checkpoints.Registration registration = Checkpoints.onCancellation(closes::incrementAndGet);
        assertThatCode(registration::close).doesNotThrowAnyException();
        assertThatCode(registration::close).doesNotThrowAnyException();
        assertThat(closes.get()).isZero();
        assertThatNullPointerException().isThrownBy(() -> Checkpoints.onCancellation(null));
    }
}
