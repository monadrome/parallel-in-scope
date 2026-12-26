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
    void snapshotsAndDeclarationsShareValuesWithoutCallingApplicationCode() {
        ScopeLocal<Object> removed = ScopeLocal.named("input");
        ScopeLocal<Object> kept = ScopeLocal.named("input");
        class Input {
            @Override
            public boolean equals(Object other) {
                throw new AssertionError("compared a value");
            }

            @Override
            public int hashCode() {
                throw new AssertionError("hashed a value");
            }

            @Override
            public String toString() {
                throw new AssertionError("rendered a value");
            }
        }
        Input value = new Input();
        ScopeContext parent =
                ScopeContext.empty().with(removed, value).with(kept, value).with(TRACE, "parent");
        ScopeContext snapshot = parent.without(removed).with(TRACE, "new").select(kept, TRACE);
        ScopeBindings declaration = ScopeBindings.INHERIT
                .where(removed, value)
                .without(removed)
                .where(TRACE, "new")
                .selectInputs(removed, kept, TRACE);
        ScopeContext resolved = declaration.resolve(parent);
        assertThat(resolved.contains(removed)).isFalse();
        assertThat(resolved.get(kept)).isSameAs(snapshot.get(kept));
        assertThat(resolved.get(TRACE)).isEqualTo(snapshot.get(TRACE));
        assertThat(parent.with(kept, value)).isSameAs(parent);
        Input replacement = new Input();
        assertThat(parent.with(kept, replacement).get(kept)).isSameAs(replacement);
    }

    @Test
    @SuppressWarnings("NullAway")
    void removalValidatesEvenWhenNoInputsCanBeInherited() {
        assertThatThrownBy(() -> ScopeBindings.INHERIT.selectInputs().without(null))
                .isInstanceOf(NullPointerException.class);
    }
}
