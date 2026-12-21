package com.moakiee.thunderbolt.mixin.ae2.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import appeng.api.stacks.AEKey;
import appeng.api.stacks.AEKeyType;
import appeng.core.localization.GuiText;
import appeng.core.localization.Tooltips;
import appeng.menu.me.crafting.CraftingPlanSummary;
import appeng.menu.me.crafting.CraftingPlanSummaryEntry;
import appeng.menu.me.crafting.CraftingStatusMenu;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.moakiee.thunderbolt.ae2.crafting.ExactPlanReport;
import com.moakiee.thunderbolt.ae2.crafting.ExactPlanReports;
import com.mojang.serialization.MapCodec;
import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.Test;

final class ClientMixinBehaviorTest {

    private static final class CraftConfirmScreenProbe extends CraftConfirmScreenMixin {
    }

    private static final class CpuSelectionListProbe extends CPUSelectionListStorageMixin {
    }

    private static final class ExactTableProbe extends ExactCraftConfirmTableMixin {
    }

    @Test
    void tooltipsByteAmountShortCircuitsInfiniteAndDelegatesNormalAmounts() throws Exception {
        var method = TooltipsByteAmountMixin.class.getDeclaredMethod(
                "thunderbolt$getInfiniteByteAmount", long.class, Operation.class);
        method.setAccessible(true);

        var called = new AtomicBoolean(false);
        Operation<Tooltips.Amount> fallback = args -> {
            called.set(true);
            return new Tooltips.Amount("orig-" + args[0], "KB");
        };

        var infinite = (Tooltips.Amount) method.invoke(null, Long.MAX_VALUE, fallback);
        assertEquals("∞", infinite.digit());
        assertEquals("", infinite.unit());
        assertEquals(false, called.get(), "infinite amount should not delegate");

        var normal = (Tooltips.Amount) method.invoke(null, 4096L, fallback);
        assertEquals(true, called.get(), "normal amount must delegate through Operation");
        assertEquals("orig-4096", normal.digit());
        assertEquals("KB", normal.unit());
    }

    @Test
    void craftConfirmScreenFormatsOnlyInfiniteCpuStatusWithoutMutatingCallerArgs() throws Exception {
        var method = CraftConfirmScreenMixin.class.getDeclaredMethod(
                "thunderbolt$formatInfiniteCpuStorage", GuiText.class, Object[].class, Operation.class);
        method.setAccessible(true);
        var probe = new CraftConfirmScreenProbe();

        var capturedArgs = new AtomicReference<Object[]>();
        Operation<MutableComponent> capture = args -> {
            capturedArgs.set((Object[]) args[1]);
            return Component.literal("ok");
        };

        Object[] infiniteArgs = new Object[] {Long.MAX_VALUE, 16};
        method.invoke(probe, GuiText.ConfirmCraftCpuStatus, infiniteArgs, capture);
        assertArrayEquals(new Object[] {"∞", 16}, capturedArgs.get());
        assertEquals(Long.MAX_VALUE, infiniteArgs[0], "caller array must not be mutated in place");

        Object[] finiteArgs = new Object[] {65536L, 8};
        method.invoke(probe, GuiText.ConfirmCraftCpuStatus, finiteArgs, capture);
        assertArrayEquals(new Object[] {65536L, 8}, capturedArgs.get());

        Object[] otherGuiTextArgs = new Object[] {Long.MAX_VALUE};
        method.invoke(probe, GuiText.BytesUsed, otherGuiTextArgs, capture);
        assertArrayEquals(new Object[] {Long.MAX_VALUE}, capturedArgs.get());

        Object[] emptyArgs = new Object[0];
        method.invoke(probe, GuiText.ConfirmCraftCpuStatus, emptyArgs, capture);
        assertEquals(0, capturedArgs.get().length);
    }

    @Test
    void cpuSelectionListFormatStoragePreservesOriginalForFiniteCapacities() throws Exception {
        var method = CPUSelectionListStorageMixin.class.getDeclaredMethod(
                "thunderbolt$formatInfiniteStorage", String.class, CraftingStatusMenu.CraftingCpuListEntry.class);
        method.setAccessible(true);
        var probe = new CpuSelectionListProbe();

        var infiniteEntry = new CraftingStatusMenu.CraftingCpuListEntry(
                0, Long.MAX_VALUE, 1, null, null, null, 0f, 0L, false);
        var finiteEntry = new CraftingStatusMenu.CraftingCpuListEntry(
                1, 65536L, 1, null, null, null, 0f, 0L, false);

        assertEquals("∞", method.invoke(probe, "9.22EB", infiniteEntry));
        assertEquals("custom-64k", method.invoke(probe, "custom-64k", finiteEntry));
    }

    @Test
    void exactCraftConfirmTableDelegatesOrdinaryEntriesAndFormatsExactReports() throws Exception {
        var describe = ExactCraftConfirmTableMixin.class.getDeclaredMethod(
                "thunderbolt$describe", CraftingPlanSummaryEntry.class, Operation.class);
        var tooltip = ExactCraftConfirmTableMixin.class.getDeclaredMethod(
                "thunderbolt$tooltip", CraftingPlanSummaryEntry.class, Operation.class);
        describe.setAccessible(true);
        tooltip.setAccessible(true);
        var probe = new ExactTableProbe();

        var key = new TestKey("stone");
        var ordinary = new CraftingPlanSummaryEntry(key, 0, 10, 5);
        List<Component> originalLines = List.of(Component.literal("vanilla"));
        var delegated = new AtomicBoolean(false);
        Operation<List<Component>> original = args -> {
            delegated.set(true);
            return originalLines;
        };

        assertSame(originalLines, describe.invoke(probe, ordinary, original));
        assertEquals(true, delegated.get());

        delegated.set(false);
        assertSame(originalLines, tooltip.invoke(probe, ordinary, original));
        assertEquals(true, delegated.get());

        var exactEntry = new CraftingPlanSummaryEntry(key, 0, Long.MAX_VALUE, 0);
        var summary = new CraftingPlanSummary(Long.MAX_VALUE, false, List.of(exactEntry));
        ExactPlanReports.attach(summary, new ExactPlanReport(
                BigInteger.valueOf(Long.MAX_VALUE).multiply(BigInteger.TWO),
                Map.of(key, new ExactPlanReport.Amounts(
                        BigInteger.ZERO,
                        BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.TEN),
                        BigInteger.ZERO)),
                false,
                false));

        delegated.set(false);
        var exactDesc = (List<?>) describe.invoke(probe, exactEntry, original);
        assertNotNull(exactDesc);
        assertEquals(false, delegated.get(), "exact entries should not fall back to truncated vanilla formatting");
    }

    @Test
    void craftConfirmScreenTitleFormatsExactReportAlgorithmNameAndPlainFallback() throws Exception {
        var formatTitle = CraftConfirmScreenMixin.class.getDeclaredMethod(
                "thunderbolt$formatConfirmTitle",
                CraftingPlanSummary.class,
                Component.class,
                Component.class);
        formatTitle.setAccessible(true);

        var origTitle = Component.literal("Crafting Plan");

        // Exact report replaces title with exact compact byte count
        var exactPlan = new CraftingPlanSummary(100, true, List.of());
        ExactPlanReports.attach(exactPlan, new ExactPlanReport(
                BigInteger.valueOf(2048), Map.of(), true, true));
        var algoName = Component.literal("Thunderbolt v3");
        assertEquals(
                GuiText.BytesUsed.text(com.moakiee.thunderbolt.ae2.crafting.ExactAmountFormatter.compact(
                        BigInteger.valueOf(2048), 1)),
                formatTitle.invoke(null, exactPlan, algoName, origTitle));

        // Normal plan with selected algorithm appends algorithm name
        var normalPlan = new CraftingPlanSummary(100, false, List.of());
        assertEquals(
                Component.translatable("gui.thunderbolt.crafting_plan.algorithm", origTitle, algoName),
                formatTitle.invoke(null, normalPlan, algoName, origTitle));

        // Empty algorithm name keeps original title untouched
        assertSame(origTitle, formatTitle.invoke(null, normalPlan, Component.empty(), origTitle));
    }

    private static final class TestKey extends AEKey {
        private static final TestKeyType TYPE = new TestKeyType();
        private final String id;

        private TestKey(String id) {
            this.id = id;
        }

        @Override public AEKeyType getType() { return TYPE; }
        @Override public AEKey dropSecondary() { return this; }
        @Override public void toTag(net.minecraft.world.level.storage.ValueOutput output) { output.putString("id", id); }
        @Override public Object getPrimaryKey() { return id; }
        @Override public Identifier getId() { return Identifier.fromNamespaceAndPath("thunderbolt_test", id); }
        @Override public void writeToPacket(RegistryFriendlyByteBuf data) {}
        @Override protected Component computeDisplayName() { return Component.literal(id); }
        @Override public void addDrops(long amount, List<ItemStack> drops, Level level, BlockPos pos) {}
        @Override public boolean hasComponents() { return false; }
        @Override public boolean equals(Object obj) { return obj instanceof TestKey other && id.equals(other.id); }
        @Override public int hashCode() { return id.hashCode(); }
    }

    private static final class TestKeyType extends AEKeyType {
        private TestKeyType() {
            super(Identifier.fromNamespaceAndPath("thunderbolt_test", "client_mixin_key"),
                    TestKey.class, Component.literal("client mixin key"));
        }

        @Override public MapCodec<? extends AEKey> codec() { return null; }
        @Override public AEKey readFromPacket(RegistryFriendlyByteBuf input) { return null; }
    }
}
