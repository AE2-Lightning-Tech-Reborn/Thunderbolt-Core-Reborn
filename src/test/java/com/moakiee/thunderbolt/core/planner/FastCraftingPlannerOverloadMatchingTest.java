package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

import appeng.api.crafting.IPatternDetails;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.AEKeyType;
import appeng.api.stacks.GenericStack;

import org.junit.jupiter.api.Test;

class FastCraftingPlannerOverloadMatchingTest {
    private static final AEKey TEMPLATE = new TestKey("paper", "");
    private static final AEKey CRAFTABLE_VARIANT = new TestKey("paper", "named-b");
    private static final AEKey OTHER_ITEM = new TestKey("iron", "damaged");

    @Test
    void nativeInputExpansionIncludesValidCraftableVariantsThatAreNotInStock() {
        IPatternDetails.IInput input = new IPatternDetails.IInput() {
            @Override public GenericStack[] getPossibleInputs() {
                return new GenericStack[] {new GenericStack(TEMPLATE, 3)};
            }
            @Override public long getMultiplier() { return 1; }
            @Override public boolean isValid(AEKey key, Level level) {
                return TEMPLATE.dropSecondary().equals(key.dropSecondary());
            }
            @Override public AEKey getRemainingKey(AEKey template) { return null; }
        };

        var expanded = FastCraftingPlanner.expandInputTemplates(
                input,
                ignored -> List.of(),
                ignored -> List.of(CRAFTABLE_VARIANT),
                null);

        assertEquals(2, expanded.size());
        assertTrue(expanded.stream().anyMatch(stack -> stack.what().equals(CRAFTABLE_VARIANT)));
        assertEquals(3L, expanded.stream()
                .filter(stack -> stack.what().equals(CRAFTABLE_VARIANT))
                .findFirst().orElseThrow().amount());
    }

    @Test
    void nativeInputExpansionFiltersEveryDiscoveredCandidateThroughIsValid() {
        IPatternDetails.IInput input = new IPatternDetails.IInput() {
            @Override public GenericStack[] getPossibleInputs() {
                return new GenericStack[] {new GenericStack(TEMPLATE, 2)};
            }
            @Override public long getMultiplier() { return 1; }
            @Override public boolean isValid(AEKey key, Level level) {
                return TEMPLATE.equals(key) || CRAFTABLE_VARIANT.equals(key);
            }
            @Override public AEKey getRemainingKey(AEKey template) { return null; }
        };

        var rejectedStock = new TestKey("paper", "rejected-stock");
        var rejectedCraftable = new TestKey("paper", "rejected-craftable");
        var expanded = FastCraftingPlanner.expandInputTemplates(
                input,
                ignored -> List.of(CRAFTABLE_VARIANT, rejectedStock),
                ignored -> List.of(CRAFTABLE_VARIANT, rejectedCraftable),
                null);

        assertEquals(List.of(TEMPLATE, CRAFTABLE_VARIANT),
                expanded.stream().map(GenericStack::what).toList());
    }

    @Test
    void directOrderYieldingToLateStrictDependencyStaysStrictAfterRebuild() {
        var modes = new FastCraftingPlanner.RequirementModes(TEMPLATE, Map.of());
        assertTrue(modes.modeFor(TEMPLATE).acceptsIdOnlyOutput());
        modes.markProcessed(TEMPLATE);
        modes.require(TEMPLATE, FastCraftingPlanner.RequirementMode.STRICT);

        assertFalse(modes.modeFor(TEMPLATE).acceptsIdOnlyOutput());
        assertEquals(FastCraftingPlanner.RequirementMode.STRICT, modes.lateChanges().get(TEMPLATE));
        var rebuilt = new FastCraftingPlanner.RequirementModes(TEMPLATE, modes.lateChanges());
        assertFalse(rebuilt.modeFor(TEMPLATE).acceptsIdOnlyOutput());

        rebuilt.require(TEMPLATE, FastCraftingPlanner.RequirementMode.ID_ONLY);
        assertEquals(FastCraftingPlanner.RequirementMode.MIXED, rebuilt.modeFor(TEMPLATE));
        assertFalse(rebuilt.modeFor(TEMPLATE).acceptsIdOnlyOutput());
    }

    @Test
    void lateStrictDemandForcesMixedModeBeforeGraphRebuild() {
        var root = new TestKey("root", "");
        var modes = new FastCraftingPlanner.RequirementModes(root, Map.of());

        modes.require(TEMPLATE, FastCraftingPlanner.RequirementMode.ID_ONLY);
        modes.markProcessed(TEMPLATE);
        modes.require(TEMPLATE, FastCraftingPlanner.RequirementMode.STRICT);

        assertEquals(FastCraftingPlanner.RequirementMode.MIXED, modes.modeFor(TEMPLATE));
        assertEquals(
                FastCraftingPlanner.RequirementMode.MIXED,
                modes.lateChanges().get(TEMPLATE));

        var rebuilt = new FastCraftingPlanner.RequirementModes(root, modes.lateChanges());
        assertEquals(FastCraftingPlanner.RequirementMode.MIXED, rebuilt.modeFor(TEMPLATE));
    }

    @Test
    void craftableIdentityIndexScansNetworkOnlyOnce() {
        var scans = new AtomicInteger();
        var index = new FastCraftingPlanner.PrimaryIdentityCraftables(() -> {
            scans.incrementAndGet();
            return List.of(TEMPLATE, CRAFTABLE_VARIANT, OTHER_ITEM);
        });

        assertEquals(List.of(TEMPLATE, CRAFTABLE_VARIANT), index.get(TEMPLATE.dropSecondary()));
        assertEquals(List.of(OTHER_ITEM), index.get(OTHER_ITEM.dropSecondary()));
        assertEquals(List.of(TEMPLATE, CRAFTABLE_VARIANT), index.get(TEMPLATE.dropSecondary()));
        assertEquals(1, scans.get());
    }

    @Test
    void craftableIdentityIndexHandlesEqualDistinctKeysOrderFreezingAndEmptyCatalog() {
        var thirdVariant = new TestKey("paper", "named-c");
        var equalDistinct = new TestKey("paper", "named-b");
        var index = new FastCraftingPlanner.PrimaryIdentityCraftables(() -> {
            var raw = new java.util.ArrayList<AEKey>();
            raw.add(null);
            raw.add(TEMPLATE);
            raw.add(OTHER_ITEM);
            raw.add(CRAFTABLE_VARIANT);
            raw.add(thirdVariant);
            raw.add(equalDistinct);
            return raw;
        });

        var paperFamily = index.get(new TestKey("paper", ""));
        var ironFamily = index.get(new TestKey("iron", ""));
        assertEquals(List.of(TEMPLATE, CRAFTABLE_VARIANT, thirdVariant, equalDistinct), paperFamily);
        assertEquals(List.of(OTHER_ITEM), ironFamily);
        assertEquals(List.of(), index.get(new TestKey("missing", "")));
        org.junit.jupiter.api.Assertions.assertThrows(
                UnsupportedOperationException.class, () -> paperFamily.add(OTHER_ITEM));
        org.junit.jupiter.api.Assertions.assertThrows(
                UnsupportedOperationException.class, () -> ironFamily.add(TEMPLATE));

        var emptyScans = new AtomicInteger();
        var emptyIndex = new FastCraftingPlanner.PrimaryIdentityCraftables(() -> {
            emptyScans.incrementAndGet();
            return List.of();
        });
        assertEquals(List.of(), emptyIndex.get(TEMPLATE.dropSecondary()));
        assertEquals(List.of(), emptyIndex.get(OTHER_ITEM.dropSecondary()));
        assertEquals(1, emptyScans.get());
    }

    @Test
    void craftableIdentityIndexMergesLateByproductsAndSignalsRebuildInOrder() {
        var byproduct = new TestKey("paper", "byproduct");
        var index = new FastCraftingPlanner.PrimaryIdentityCraftables(
                () -> List.of(TEMPLATE, CRAFTABLE_VARIANT, OTHER_ITEM));

        index.beginPass();
        assertEquals(List.of(TEMPLATE, CRAFTABLE_VARIANT), index.get(TEMPLATE.dropSecondary()));
        assertFalse(index.hasLateByproducts());

        index.addByproduct(byproduct);
        assertTrue(index.hasLateByproducts());

        index.beginPass();
        assertFalse(index.hasLateByproducts());
        assertEquals(List.of(TEMPLATE, CRAFTABLE_VARIANT, byproduct),
                index.get(TEMPLATE.dropSecondary()));
        // Duplicate byproduct in an already-queried family must not spuriously re-trigger rebuild.
        index.addByproduct(byproduct);
        assertFalse(index.hasLateByproducts());
    }

    @Test
    void craftableIdentityIndexDoesNotPublishPartialIndexOnCancellationAndRetriesCleanly() {
        var scans = new AtomicInteger();
        var thirdVariant = new TestKey("paper", "named-c");
        var index = new FastCraftingPlanner.PrimaryIdentityCraftables(() -> {
            scans.incrementAndGet();
            return List.of(TEMPLATE, CRAFTABLE_VARIANT, OTHER_ITEM, thirdVariant);
        });
        var context = new com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext() {
            private int checks;
            @Override public long deadlineNanos() { return Long.MAX_VALUE; }
            @Override public void report(com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot snapshot) {}
            @Override public void checkpoint() {
                if (++checks == 3) {
                    throw new java.util.concurrent.CancellationException("mid-scan cancel");
                }
            }
        };

        try (var ignored = PlanningCancellation.bind(context)) {
            org.junit.jupiter.api.Assertions.assertThrows(
                    java.util.concurrent.CancellationException.class,
                    () -> index.get(TEMPLATE.dropSecondary()));
        }
        assertEquals(1, scans.get());

        // Retry after cancellation clears must rebuild the complete index instead of serving partial state.
        assertEquals(List.of(TEMPLATE, CRAFTABLE_VARIANT, thirdVariant),
                index.get(TEMPLATE.dropSecondary()));
        assertEquals(List.of(OTHER_ITEM), index.get(OTHER_ITEM.dropSecondary()));
        assertEquals(2, scans.get());
    }

    @Test
    void nonCraftingPatternDoesNotEnableDurabilityInference() {
        IPatternDetails processingLikePattern = new IPatternDetails() {
            @Override public appeng.api.stacks.AEItemKey getDefinition() { return null; }
            @Override public IInput[] getInputs() { return new IInput[0]; }
            @Override public List<GenericStack> getOutputs() { return List.of(); }
        };

        assertFalse(FastCraftingPlanner.isCraftingPattern(processingLikePattern));
    }

    private static final class TestKey extends AEKey {
        private static final TestKeyType TYPE = new TestKeyType();
        private final String id;
        private final String variant;

        private TestKey(String id, String variant) {
            this.id = id;
            this.variant = variant;
        }

        @Override public AEKeyType getType() { return TYPE; }
        @Override public AEKey dropSecondary() { return new TestKey(id, ""); }
        @Override public CompoundTag toTag(net.minecraft.core.HolderLookup.Provider registries) {
            return new CompoundTag();
        }
        @Override public Object getPrimaryKey() { return id; }
        @Override public ResourceLocation getId() {
            return ResourceLocation.fromNamespaceAndPath("thunderbolt_test", id);
        }
        @Override public void writeToPacket(RegistryFriendlyByteBuf data) { }
        @Override protected Component computeDisplayName() { return Component.literal(id + variant); }
        @Override public void addDrops(long amount, List<ItemStack> drops, Level level, BlockPos pos) { }
        @Override public boolean hasComponents() { return !variant.isEmpty(); }
        @Override public boolean equals(Object obj) {
            return obj instanceof TestKey other && id.equals(other.id) && variant.equals(other.variant);
        }
        @Override public int hashCode() { return 31 * id.hashCode() + variant.hashCode(); }
    }

    private static final class TestKeyType extends AEKeyType {
        private TestKeyType() {
            super(ResourceLocation.fromNamespaceAndPath("thunderbolt_test", "planner_overload_key"),
                    TestKey.class, Component.literal("planner overload key"));
        }
        @Override public MapCodec<? extends AEKey> codec() { return null; }
        @Override public AEKey readFromPacket(RegistryFriendlyByteBuf input) { return null; }
    }
}
