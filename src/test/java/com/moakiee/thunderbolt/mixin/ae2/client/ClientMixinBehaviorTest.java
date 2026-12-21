package com.moakiee.thunderbolt.mixin.ae2.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import appeng.api.stacks.AEItemKey;
import appeng.core.localization.GuiText;
import appeng.core.localization.Tooltips;
import appeng.menu.me.crafting.CraftingPlanSummary;
import appeng.menu.me.crafting.CraftingPlanSummaryEntry;
import appeng.menu.me.crafting.CraftingStatusMenu;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.moakiee.thunderbolt.ae2.crafting.ExactPlanReport;
import com.moakiee.thunderbolt.ae2.crafting.ExactPlanReports;
import com.moakiee.thunderbolt.test.MinecraftTestBootstrap;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.Test;

final class ClientMixinBehaviorTest {
    static {
        MinecraftTestBootstrap.ensureInitialized();
    }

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
        assertFalse(called.get(), "infinite amount should not delegate");

        var normal = (Tooltips.Amount) method.invoke(null, 4096L, fallback);
        assertTrue(called.get(), "normal amount must delegate through Operation");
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
                "thunderbolt$formatInfiniteStorage",
                CraftingStatusMenu.CraftingCpuListEntry.class,
                Operation.class);
        method.setAccessible(true);
        var probe = new CpuSelectionListProbe();

        var infiniteEntry = new CraftingStatusMenu.CraftingCpuListEntry(
                0, Long.MAX_VALUE, 1, null, null, null, 0f, 0L);
        var finiteEntry = new CraftingStatusMenu.CraftingCpuListEntry(
                1, 65536L, 1, null, null, null, 0f, 0L);

        var delegated = new AtomicBoolean(false);
        Operation<String> original = args -> {
            delegated.set(true);
            return "custom-64k";
        };

        assertEquals("∞", method.invoke(probe, infiniteEntry, original));
        assertFalse(delegated.get());

        assertEquals("custom-64k", method.invoke(probe, finiteEntry, original));
        assertTrue(delegated.get());
    }

    @Test
    void exactCraftConfirmTableDelegatesOrdinaryLinesAndReplacesExactAmounts() throws Exception {
        var describe = ExactCraftConfirmTableMixin.class.getDeclaredMethod(
                "thunderbolt$describe",
                List.class,
                Object.class,
                Operation.class,
                CraftingPlanSummaryEntry.class);
        describe.setAccessible(true);
        var probe = new ExactTableProbe();

        var key = AEItemKey.of(Items.STONE);
        var ordinary = new CraftingPlanSummaryEntry(key, 0, 10, 5);
        List<Component> lines = new ArrayList<>();
        Operation<Boolean> add = args -> {
            @SuppressWarnings("unchecked")
            List<Component> target = (List<Component>) args[0];
            return target.add((Component) args[1]);
        };

        Component vanillaLine = Component.literal("vanilla");
        assertTrue((boolean) describe.invoke(probe, lines, vanillaLine, add, ordinary));
        assertEquals(List.of(vanillaLine), lines);

        var exactEntry = new CraftingPlanSummaryEntry(key, 0, Long.MAX_VALUE, 0);
        var summary = new CraftingPlanSummary(Long.MAX_VALUE, false, List.of(exactEntry));
        ExactPlanReports.attach(summary, new ExactPlanReport(
                BigInteger.valueOf(Long.MAX_VALUE).multiply(BigInteger.TWO),
                Map.of(key, new ExactPlanReport.Amounts(
                        BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.TEN),
                        BigInteger.ZERO,
                        BigInteger.ZERO)),
                false,
                false));

        lines.clear();
        Component storedLine = GuiText.FromStorage.text("9.22E");
        assertTrue((boolean) describe.invoke(probe, lines, storedLine, add, exactEntry));
        assertEquals(1, lines.size());
        assertFalse(lines.get(0).equals(storedLine), "exact amount line should replace truncated vanilla text");
    }

    @Test
    void craftConfirmScreenTitleFormatsExactReportAlgorithmNameAndPlainFallback() throws Exception {
        var appendTitle = CraftConfirmScreenMixin.class.getDeclaredMethod(
                "thunderbolt$appendAlgorithmName",
                appeng.menu.me.crafting.CraftConfirmMenu.class,
                Component.class);
        appendTitle.setAccessible(true);

        var menu = allocateUnchecked(AlgorithmConfirmMenuStub.class);
        var origTitle = Component.literal("Crafting Plan");

        // Exact report replaces title with exact compact byte count
        var exactPlan = new CraftingPlanSummary(100, true, List.of());
        ExactPlanReports.attach(exactPlan, new ExactPlanReport(
                BigInteger.valueOf(2048), Map.of(), true, true));
        menu.plan = exactPlan;
        menu.algorithmName = Component.literal("Thunderbolt v3");
        assertEquals(
                GuiText.BytesUsed.text(com.moakiee.thunderbolt.ae2.crafting.ExactAmountFormatter.compact(
                        BigInteger.valueOf(2048), 1)),
                appendTitle.invoke(null, menu, origTitle));

        // Normal plan with selected algorithm appends algorithm name
        menu.plan = new CraftingPlanSummary(100, false, List.of());
        assertEquals(
                Component.translatable("gui.thunderbolt.crafting_plan.algorithm", origTitle, menu.algorithmName),
                appendTitle.invoke(null, menu, origTitle));

        // Empty algorithm name keeps original title untouched
        menu.algorithmName = Component.empty();
        assertSame(origTitle, appendTitle.invoke(null, menu, origTitle));
    }

    private static final class AlgorithmConfirmMenuStub extends appeng.menu.me.crafting.CraftConfirmMenu
            implements com.moakiee.thunderbolt.core.crafting.algorithm.menu.CraftingAlgorithmNameMenu {
        CraftingPlanSummary plan;
        Component algorithmName;

        AlgorithmConfirmMenuStub() {
            super(0, null, null);
        }

        @Override
        public CraftingPlanSummary getPlan() {
            return plan;
        }

        @Override
        public Component thunderbolt$getCraftingAlgorithmName() {
            return algorithmName;
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocateUnchecked(Class<T> type) throws Exception {
        var theUnsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        var unsafe = (sun.misc.Unsafe) theUnsafe.get(null);
        return (T) unsafe.allocateInstance(type);
    }
}
