package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class ScopeBindingsTest {
    private static final ScopeLocal<String> TENANT = ScopeLocal.named("tenant");
    private static final ScopeLocal<String> TRACE = ScopeLocal.named("trace");

    @Test
    void removingAnOverrideAlsoHidesTheParentAcrossSelections() {
        ScopeContext parent = ScopeContext.empty().with(TENANT, "parent").with(TRACE, "live");
        ScopeBindings original = ScopeBindings.INHERIT.where(TENANT, "override");
        ScopeBindings removed = original.without(TENANT);
        assertThat(removed.resolve(parent).contains(TENANT)).isFalse();
        assertThat(removed.resolve(parent).get(TRACE)).isEqualTo("live");
        ScopeBindings selected = removed.selectInputs(TENANT, TRACE);
        assertThat(selected.resolve(parent).contains(TENANT)).isFalse();
        assertThat(selected.where(TENANT, "new")
                        .selectInputs(TENANT)
                        .resolve(parent)
                        .get(TENANT))
                .isEqualTo("new");
        assertThat(original.resolve(parent).get(TENANT)).isEqualTo("override");
        assertThat(parent.get(TENANT)).isEqualTo("parent");
    }

    @Test
    void removingAfterSelectionCannotWidenInheritance() {
        ScopeContext parent = ScopeContext.empty().with(TENANT, "parent").with(TRACE, "live");
        ScopeBindings selected = ScopeBindings.INHERIT.selectInputs(TENANT).without(TENANT);
        ScopeContext resolved = selected.selectInputs(TENANT, TRACE).resolve(parent);
        assertThat(resolved.contains(TENANT)).isFalse();
        assertThat(resolved.contains(TRACE)).isFalse();
        assertThat(ScopeBindings.replace(parent).without(TENANT).resolve(parent).contains(TENANT))
                .isFalse();
    }

    @Test
    @SuppressWarnings("NullAway")
    void removalValidatesEvenWhenNoInputsCanBeInherited() {
        assertThatThrownBy(() -> ScopeBindings.INHERIT.selectInputs().without(null))
                .isInstanceOf(NullPointerException.class);
    }
}
