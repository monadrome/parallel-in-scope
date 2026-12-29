package io.github.monadrome.parallelinscope;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.google.common.util.concurrent.Futures;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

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

    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void eachAdmissionMintsFreshIdentitiesAndOnlyBatchElementsShareAUnit() {
        Duration limit = Duration.ofSeconds(10);
        ParId id = ParId.of("worker");
        try (var fixture = new RuntimeAdmissionFixture();
                var runtime = ParRuntime.builder()
                        .register(id, fixture.direct)
                        .recordTimings()
                        .build()) {
            Par par = runtime.par(id);
            Set<TaskId> seen = new HashSet<>();
            for (int size = 1; size <= 4; size++) {
                List<Integer> positions = new ArrayList<>();
                for (int index = 0; index < size; index++) positions.add(index);
                // The last position always wins, so every prior failure has a published observation.
                for (int mask = 0; mask < (1 << (size - 1)); mask++) {
                    String input = "size=" + size + " mask=" + mask;
                    int failures = mask;
                    var race = par.batch("race", limit)
                            .parallelism(1)
                            .map(positions, i -> {
                                if ((failures & (1 << i)) != 0) throw new IllegalStateException("candidate");
                                return i;
                            })
                            .raceK(size - Integer.bitCount(mask));
                    TaskId.Unit unit = requireNonNull(
                            requireNonNull(race.completions().get(0)).unitId());
                    assertThat(seen.add(unit)).as(input).isTrue();
                    for (int index : positions) {
                        var element = requireNonNull(race.completions().get(index));
                        assertThat(element.unitId()).as(input).isEqualTo(unit);
                        assertThat(element.groupId()).as(input).isNull();
                    }
                    var group = runtime.group("group", limit)
                            .adopt(TaskKey.named("source"), Futures.immediateFuture(mask))
                            .par(TaskKey.named("local"), par, () -> 1)
                            .combineValues(TaskKey.named("last"), par, values -> 2)
                            .runAll()
                            .orThrow();
                    assertThat(seen.add(group.groupId())).as(input).isTrue();
                    for (var member : List.of(
                            requireNonNull(group.members().get("local")),
                            requireNonNull(group.members().get("source")),
                            requireNonNull(group.terminal()))) {
                        assertThat(seen.add(requireNonNull(member.unitId())))
                                .as(input)
                                .isTrue();
                        assertThat(member.groupId()).as(input).isNull();
                    }
                }
            }
        }
    }
}
