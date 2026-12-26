package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.time.Duration;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ScopeBindingsTest {
    private static final ScopeLocal<String> TENANT = ScopeLocal.named("tenant");
    private static final ScopeLocal<String> TRACE = ScopeLocal.named("trace");

    @Test
    void explicitBindingsSurviveSourceChangesAndTheLastBindingWins() {
        ScopeContext parent = ScopeContext.empty().with(TENANT, "parent").with(TRACE, "live");
        ScopeBindings original = ScopeBindings.INHERIT.binding(TENANT, "override");
        ScopeBindings selected = original.inheritOnly(TRACE);
        assertThat(resolve(selected, parent).get(TENANT)).isEqualTo("override");
        assertThat(resolve(selected.inheritExcept(TENANT), parent).get(TENANT)).isEqualTo("override");
        ScopeContext snapshot = ScopeContext.empty().with(TENANT, "other").with(TRACE, "saved");
        ScopeBindings based = selected.baseContext(snapshot);
        assertThat(resolve(based, parent).get(TENANT)).isEqualTo("override");
        assertThat(resolve(based, parent).get(TRACE)).isEqualTo("saved");
        ScopeBindings rebound = based.binding(TENANT, "new").inheritNone();
        assertThat(resolve(rebound, parent).get(TENANT)).isEqualTo("new");
        assertThat(resolve(rebound, parent).contains(TRACE)).isFalse();
        assertThat(resolve(original, parent).get(TENANT)).isEqualTo("override");
        assertThat(resolve(original, parent).get(TRACE)).isEqualTo("live");
        assertThat(parent.get(TENANT)).isEqualTo("parent");
    }

    @ParameterizedTest(name = "snapshot first = {0}")
    @ValueSource(booleans = {true, false})
    void reusableOptionsReleaseShadowedSnapshotValues(boolean snapshotFirst) {
        OverriddenSnapshot saved = new OverriddenSnapshot(snapshotFirst);
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> {
            System.gc();
            return saved.shadowed.get() == null;
        });
        ScopeContext resolved = saved.options
                .resolveContext(ActiveBindings.EMPTY, BindingLifetime.DEFAULT)
                .snapshot();
        assertThat(resolved.get(saved.key)).isSameAs(saved.replacement);
        assertThat(resolved.get(saved.other)).isSameAs(saved.kept);
        Reference.reachabilityFence(saved.options);
    }

    // Keep the original context and value off the stack while checking collection.
    private static final class OverriddenSnapshot {
        final ScopeLocal<Object> key = ScopeLocal.named("request");
        final ScopeLocal<Object> other = ScopeLocal.named("request");
        final Object replacement = new Object();
        final Object kept = new Object();
        final WeakReference<Object> shadowed;
        final TaskOptions options;

        OverriddenSnapshot(boolean snapshotFirst) {
            Object request = new Object();
            shadowed = new WeakReference<>(request);
            ScopeContext snapshot = ScopeContext.empty().with(key, request).with(other, kept);
            TaskOptions defaults = TaskOptions.inheritTimeout();
            options = snapshotFirst
                    ? defaults.baseContext(snapshot).binding(key, replacement)
                    : defaults.binding(key, replacement).baseContext(snapshot);
            assertThat(snapshot.get(key)).isSameAs(request);
        }
    }

    @Test
    void onlyTheLastSourceSelectsInheritedValues() {
        ScopeContext parent = ScopeContext.empty().with(TENANT, "parent").with(TRACE, "live");
        ScopeContext saved = ScopeContext.empty().with(TRACE, "saved");
        ScopeBindings based = ScopeBindings.INHERIT.baseContext(saved);

        ScopeBindings none = based.inheritNone();
        assertThat(resolve(none, parent).contains(TENANT)).isFalse();
        assertThat(resolve(none, parent).contains(TRACE)).isFalse();
        ScopeBindings onlyTenant = none.inheritOnly(TENANT);
        assertThat(resolve(onlyTenant, parent).get(TENANT)).isEqualTo("parent");
        assertThat(resolve(onlyTenant, parent).contains(TRACE)).isFalse();
        ScopeBindings onlyTrace = onlyTenant.inheritOnly(TRACE);
        assertThat(resolve(onlyTrace, parent).get(TRACE)).isEqualTo("live");
        assertThat(resolve(onlyTrace, parent).contains(TENANT)).isFalse();
        ScopeBindings exceptTrace = onlyTrace.inheritExcept(TRACE);
        assertThat(resolve(exceptTrace, parent).get(TENANT)).isEqualTo("parent");
        assertThat(resolve(exceptTrace, parent).contains(TRACE)).isFalse();
        assertThat(resolve(exceptTrace.inheritExcept(TENANT), parent).get(TRACE))
                .isEqualTo("live");
        assertThat(resolve(based.inheritAll(), parent).get(TRACE)).isEqualTo("live");
        assertThat(resolve(none.inheritExcept(), parent).get(TENANT)).isEqualTo("parent");
        assertThat(resolve(based.inheritOnly(), parent).contains(TRACE)).isFalse();
        assertThat(resolve(based.baseContext(ScopeContext.empty()), parent).contains(TRACE))
                .isFalse();
        assertThat(resolve(based, parent).contains(TENANT)).isFalse();
        assertThat(resolve(based, parent).get(TRACE)).isEqualTo("saved");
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
        ScopeLocal<?>[] keys = {removed, removed, ScopeLocal.named("unknown")};
        ScopeBindings declaration = ScopeBindings.INHERIT.binding(TRACE, "new").inheritExcept(keys);
        keys[0] = kept;
        keys[1] = kept;
        ScopeContext resolved = resolve(declaration, parent);
        assertThat(resolved.contains(removed)).isFalse();
        assertThat(resolved.get(kept)).isSameAs(snapshot.get(kept));
        assertThat(resolved.get(TRACE)).isEqualTo(snapshot.get(TRACE));
        assertThat(parent.with(kept, value)).isSameAs(parent);
        assertThat(resolve(declaration.binding(kept, value), parent).get(kept)).isSameAs(value);
        Input replacement = new Input();
        assertThat(parent.with(kept, replacement).get(kept)).isSameAs(replacement);

        ScopeBindings saved = ScopeBindings.INHERIT.baseContext(parent);
        ScopeContext overridden = resolve(saved.binding(removed, replacement), ScopeContext.empty());
        assertThat(overridden.get(removed)).isSameAs(replacement);
        assertThat(overridden.get(kept)).isSameAs(value);
        assertThat(resolve(saved, ScopeContext.empty()).get(removed)).isSameAs(value);
        ScopeBindings explicitFirst =
                ScopeBindings.INHERIT.binding(removed, replacement).baseContext(parent);
        assertThat(resolve(explicitFirst, ScopeContext.empty()).get(removed)).isSameAs(replacement);
    }

    @Test
    @SuppressWarnings("NullAway")
    void sourceSelectionValidatesEvenWhenNoInputsCanBeInherited() {
        ScopeBindings none = ScopeBindings.INHERIT.inheritNone();
        assertThatThrownBy(() -> none.inheritOnly((ScopeLocal<?>[]) null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> none.inheritOnly(TRACE, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> none.inheritExcept((ScopeLocal<?>[]) null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> none.inheritExcept(TRACE, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> none.baseContext(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> none.binding(null, "value")).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> none.binding(TENANT, null)).isInstanceOf(NullPointerException.class);
    }

    private static ScopeContext resolve(ScopeBindings declaration, ScopeContext parent) {
        return declaration
                .resolveContext(ActiveBindings.of(parent), BindingLifetime.DEFAULT)
                .snapshot();
    }
}
