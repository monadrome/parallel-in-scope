package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Properties of {@code design/task-identity.md}. */
class TaskIdentityPropertyTest {
    @Test
    @SuppressWarnings("NullAway") // Exercise the id factory null guard.
    void unitAndRunLabelsRoundTripWithoutColliding() {
        List<String> names = IdentifierLabels.valid();
        Map<TaskId, String> tasks = new HashMap<>();
        for (String name : names) {
            tasks.put(TaskId.unit(name), "unit-" + name);
            tasks.put(TaskId.group(name), "group-" + name);
        }
        assertThat(tasks).hasSize(2 * names.size());
        for (String name : names) {
            String copy = new String(name.toCharArray());
            assertThat(tasks.get(TaskId.unit(copy))).isEqualTo("unit-" + name);
            assertThat(tasks.get(TaskId.group(copy))).isEqualTo("group-" + name);
            assertThat(TaskId.unit(copy)).isNotEqualTo(TaskId.group(copy));
        }
        for (String blank : IdentifierLabels.blanks()) {
            assertThatIllegalArgumentException().isThrownBy(() -> TaskId.unit(blank));
            assertThatIllegalArgumentException().isThrownBy(() -> TaskId.group(blank));
        }
        assertThatNullPointerException().isThrownBy(() -> TaskId.unit(null));
        assertThatNullPointerException().isThrownBy(() -> TaskId.group(null));
    }
}
