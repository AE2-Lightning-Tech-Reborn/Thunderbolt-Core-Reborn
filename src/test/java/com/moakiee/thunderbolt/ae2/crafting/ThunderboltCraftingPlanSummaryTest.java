package com.moakiee.thunderbolt.ae2.crafting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import appeng.api.crafting.IPatternDetails;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.AEKeyType;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.CraftingPlan;
import appeng.menu.me.crafting.CraftingPlanSummary;
import appeng.menu.me.crafting.CraftingPlanSummaryEntry;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

import com.moakiee.thunderbolt.api.crafting.CraftingPlanningEngines;

class ThunderboltCraftingPlanSummaryTest {
    private static final AEKey MATERIAL = new TestKey("material");
    private static final AEKey EMITTED = new TestKey("emitted");
    private static final AEKey PRODUCT = new TestKey("product");

    @Test
    void routesEveryProxyEngineButLeavesAe2VanillaOnItsNativeSummary() {
        assertFalse(ThunderboltCraftingPlanSummary.handles(null));
        assertFalse(ThunderboltCraftingPlanSummary.handles(
                CraftingPlanningEngines.VANILLA_ID));
        assertTrue(ThunderboltCraftingPlanSummary.handles(
                new ResourceLocation("another_mod", "registered_engine")));
        assertTrue(ThunderboltCraftingPlanSummary.handles(
                CraftingPlanningEngines.ALL_FAILED_ID));
    }

    @Test
    void simulationSummaryUsesThePlanningSnapshotSplit() {
        var used = new KeyCounter();
        used.add(MATERIAL, 83_751_862_233L);
        var missing = new KeyCounter();
        missing.add(MATERIAL, 303_668_626_767L);
        var plan = new CraftingPlan(
                null,
                123L,
                true,
                false,
                used,
                new KeyCounter(),
                missing,
                Map.of());

        var summary = ThunderboltCraftingPlanSummary.fromPlan(plan);

        assertEquals(123L, summary.getUsedBytes());
        assertTrue(summary.isSimulation());
        assertEquals(1, summary.getEntries().size());
        var entry = summary.getEntries().get(0);
        assertEquals(MATERIAL, entry.getWhat());
        assertEquals(83_751_862_233L, entry.getStoredAmount());
        assertEquals(303_668_626_767L, entry.getMissingAmount());
        assertEquals(0L, entry.getCraftAmount());
    }

    @Test
    void successfulProxyPlanDoesNotInventMissingItems() {
        var used = new KeyCounter();
        used.add(MATERIAL, 10L);
        var plan = new CraftingPlan(
                null,
                1L,
                false,
                false,
                used,
                new KeyCounter(),
                new KeyCounter(),
                Map.of());

        var entry = ThunderboltCraftingPlanSummary.fromPlan(plan).getEntries().get(0);

        assertEquals(10L, entry.getStoredAmount());
        assertEquals(0L, entry.getMissingAmount());
    }

    @Test
    void preservesEmitterAndPatternCraftingAmounts() {
        var used = new KeyCounter();
        used.add(MATERIAL, 4L);
        var emitted = new KeyCounter();
        emitted.add(EMITTED, 2L);
        var pattern = new FakePattern(PRODUCT, 3L);
        var plan = new CraftingPlan(
                null,
                1L,
                false,
                false,
                used,
                emitted,
                new KeyCounter(),
                Map.of(pattern, 5L));

        var summary = ThunderboltCraftingPlanSummary.fromPlan(plan);

        assertEquals(4L, entry(summary, MATERIAL).getStoredAmount());
        assertEquals(2L, entry(summary, EMITTED).getStoredAmount());
        assertEquals(2L, entry(summary, EMITTED).getCraftAmount());
        assertEquals(15L, entry(summary, PRODUCT).getCraftAmount());
    }

    @Test
    void overflowKeepsExactDisplayAmountsWithoutMakingPlanPreviewOnly() {
        var used = new KeyCounter(); used.add(PRODUCT, Long.MAX_VALUE);
        var emitted = new KeyCounter(); emitted.add(PRODUCT, 2);
        var plan = new CraftingPlan(null, 1, false, false, used, emitted, new KeyCounter(),
                Map.of(new FakePattern(PRODUCT, Long.MAX_VALUE), 3L));
        var summary = ThunderboltCraftingPlanSummary.fromPlan(plan);
        var exact = ExactPlanReports.get(summary);
        var max = java.math.BigInteger.valueOf(Long.MAX_VALUE);
        assertFalse(summary.isSimulation());
        assertFalse(exact.previewOnly());
        assertEquals(max.add(java.math.BigInteger.TWO), exact.entries().get(PRODUCT).stored());
        assertEquals(max.multiply(java.math.BigInteger.valueOf(3)).add(java.math.BigInteger.TWO),
                exact.entries().get(PRODUCT).crafting());
        assertEquals(Long.MAX_VALUE, entry(summary, PRODUCT).getCraftAmount());
        assertEquals(Long.MAX_VALUE, entry(summary, PRODUCT).getStoredAmount());
    }

    private static CraftingPlanSummaryEntry entry(CraftingPlanSummary summary, AEKey key) {
        return summary.getEntries().stream()
                .filter(entry -> entry.getWhat().equals(key))
                .findFirst()
                .orElseThrow();
    }

    private record FakePattern(AEKey output, long amount) implements IPatternDetails {
        @Override public AEItemKey getDefinition() { return null; }
        @Override public IInput[] getInputs() { return new IInput[0]; }
        @Override public GenericStack[] getOutputs() {
            return new GenericStack[] { new GenericStack(output, amount) };
        }
    }

    @Test
    void reportPreflightMatchesCountAndEncodedBodyLimits() throws Exception {
        try (var ignored = openKeyRegistry(TestKey.TYPE)) {
            var buffer = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
            try {
                var rows = new HashMap<AEKey, ExactPlanReport.Amounts>();
                // One byte for this key's type, two each for zero stored and missing,
                // then a one-byte length and 58 amount bytes. 8192 * 64 == 512 KiB.
                var fitting = new ExactPlanReport.Amounts(BigInteger.ZERO, BigInteger.ZERO, BigInteger.ONE.shiftLeft(456));
                for (int i = 0; i < 8192; i++) rows.put(new TestKey("part" + i), fitting);
                var exact = new ExactPlanReport(BigInteger.ONE, rows, false, false);
                assertTrue(exact.fitsPacket());
                exact.write(buffer);
                assertEquals(512 * 1024 + 6, buffer.writerIndex());
                buffer.clear();

                rows.put(new TestKey("part1"), new ExactPlanReport.Amounts(
                        BigInteger.ZERO, BigInteger.ZERO, BigInteger.ONE.shiftLeft(464)));
                var overBytes = new ExactPlanReport(BigInteger.ONE, rows, false);
                assertFalse(overBytes.fitsPacket());
                assertThrows(IllegalArgumentException.class, () -> overBytes.write(buffer));
                buffer.clear();

                var small = new ExactPlanReport.Amounts(BigInteger.ZERO, BigInteger.ZERO, BigInteger.ONE);
                rows.replaceAll((key, value) -> small);
                rows.put(PRODUCT, small);
                var overCount = new ExactPlanReport(BigInteger.ONE, rows, false, false);
                assertFalse(overCount.fitsPacket());
                assertThrows(IllegalArgumentException.class, () -> overCount.write(buffer));
                assertEquals(0, buffer.writerIndex());
            } finally {
                buffer.release();
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static AutoCloseable openKeyRegistry(AEKeyType... extraTypes) throws ReflectiveOperationException {
        var field = appeng.api.stacks.AEKeyTypesInternal.class.getDeclaredField("registry");
        field.setAccessible(true);
        var previous = field.get(null);
        var constructor = net.minecraftforge.registries.ForgeRegistry.class.getDeclaredConstructor(
                net.minecraftforge.registries.RegistryManager.class,
                ResourceLocation.class,
                net.minecraftforge.registries.RegistryBuilder.class);
        constructor.setAccessible(true);
        var registry = (net.minecraftforge.registries.ForgeRegistry<AEKeyType>)
                constructor.newInstance(net.minecraftforge.registries.RegistryManager.ACTIVE,
                        new ResourceLocation("thunderbolt_test", "summary_key_types"),
                        new net.minecraftforge.registries.RegistryBuilder<AEKeyType>());
        registry.register(AEKeyType.items().getId(), AEKeyType.items());
        registry.register(AEKeyType.fluids().getId(), AEKeyType.fluids());
        for (var type : extraTypes) registry.register(type.getId(), type);
        java.util.function.Supplier<net.minecraftforge.registries.IForgeRegistry<AEKeyType>> supplier = () -> registry;
        field.set(null, supplier);
        return () -> field.set(null, previous);
    }

    private static final class TestKey extends AEKey {
        private static final TestKeyType TYPE = new TestKeyType();
        private final String id;

        private TestKey(String id) {
            this.id = id;
        }

        @Override public AEKeyType getType() { return TYPE; }
        @Override public AEKey dropSecondary() { return this; }
        @Override public CompoundTag toTag() {
            var tag = new CompoundTag();
            tag.putString("id", id);
            return tag;
        }
        @Override public Object getPrimaryKey() { return id; }
        @Override public ResourceLocation getId() {
            return new ResourceLocation("thunderbolt_test", id);
        }
        @Override public void writeToPacket(FriendlyByteBuf data) { }
        @Override protected Component computeDisplayName() { return Component.literal(id); }
        @Override public void addDrops(
                long amount, List<ItemStack> drops, Level level, BlockPos pos) { }
        @Override public boolean equals(Object obj) {
            return obj instanceof TestKey other && id.equals(other.id);
        }
        @Override public int hashCode() { return id.hashCode(); }
    }

    private static final class TestKeyType extends AEKeyType {
        private TestKeyType() {
            super(new ResourceLocation("thunderbolt_test", "summary_key"),
                    TestKey.class, Component.literal("summary key"));
        }

        @Override public AEKey readFromPacket(FriendlyByteBuf input) { return null; }
        @Override public AEKey loadKeyFromTag(CompoundTag tag) { return null; }
    }
}
