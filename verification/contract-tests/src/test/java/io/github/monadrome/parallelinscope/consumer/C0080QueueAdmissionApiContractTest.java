package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Locale;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0080")
class C0080QueueAdmissionApiContractTest {

    // CONTRACT-TDD-001 C-01
    @Test
    public void candidate001optionsOmitQueueAdmissionAndLegacyAdapterIsAbsent() {
        ClassLoader loader = C0080QueueAdmissionApiContractTest.class.getClassLoader();

        for (String typeName : Arrays.asList(
                "io.github.monadrome.parallelinscope.BatchOptions",
                "io.github.monadrome.parallelinscope.TaskOptions")) {
            Class<?> optionsType = assertDoesNotThrowClass(typeName, loader);
            for (Method method : optionsType.getMethods()) {
                assertFalse(
                        method.getName().toLowerCase(Locale.ROOT).equals("rejectenqueue"),
                        typeName + " exposes queue-admission method " + method.getName());
            }
        }

        assertThrows(
                ClassNotFoundException.class,
                () -> Class.forName("io.github.monadrome.parallelinscope.SubmissionAwareBlockingQueue", false, loader));
    }

    private static Class<?> assertDoesNotThrowClass(String typeName, ClassLoader loader) {
        try {
            return Class.forName(typeName, false, loader);
        } catch (ClassNotFoundException missing) {
            throw new AssertionError("Missing public option type " + typeName, missing);
        }
    }
}
