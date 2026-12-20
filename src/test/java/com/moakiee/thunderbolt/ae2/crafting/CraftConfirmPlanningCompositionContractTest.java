package com.moakiee.thunderbolt.ae2.crafting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import appeng.menu.me.crafting.CraftingPlanSummary;
import com.moakiee.thunderbolt.mixin.ae2.client.CraftConfirmScreenMixin;
import net.minecraft.network.chat.Component;
import org.junit.jupiter.api.Test;

final class CraftConfirmPlanningCompositionContractTest {
    @Test
    void previewShowsSyncedFailureWithoutReplacingNormalCpuStatus() throws Exception {
        var select = CraftConfirmScreenMixin.class.getDeclaredMethod("thunderbolt$confirmationStatus",
                CraftingPlanSummary.class, Component.class, Component.class);
        select.setAccessible(true);
        var status = Component.literal("CPU ready");
        var error = Component.translatable("gui.thunderbolt.exact_plan.report_too_large");
        var preview = Component.translatable("gui.thunderbolt.exact_plan.preview");
        var plan = new CraftingPlanSummary(1, true, List.of());
        assertSame(status, select.invoke(null, null, status, error));
        assertSame(status, select.invoke(null, plan, status, error));
        ExactPlanReports.attach(plan, new ExactPlanReport(BigInteger.ONE, Map.of(), true, true));
        assertEquals(preview, select.invoke(null, plan, status, null));
        assertEquals(preview, select.invoke(null, plan, status, Component.empty()));
        assertSame(error, select.invoke(null, plan, status, error));
        var executable = new CraftingPlanSummary(1, false, List.of());
        ExactPlanReports.attach(executable, new ExactPlanReport(BigInteger.ONE, Map.of(), false, false));
        assertSame(status, select.invoke(null, executable, status, error));
    }

    @Test
    void calculationTrackingComposesWithOtherPlannerHooks() throws Exception {
        String source = Files.readString(Path.of(
                "src/main/java/com/moakiee/thunderbolt/mixin/ae2/crafting/"
                        + "CraftConfirmMenuMixin.java"));

        int hook = source.indexOf("private Future<ICraftingPlan> thunderbolt$trackCalculation(");
        int nextHook = source.indexOf("    @Inject(", hook);
        String hookSource = source.substring(hook, nextHook);

        assertTrue(source.lastIndexOf("@WrapOperation(", hook) >= 0,
                "the calculation hook must compose with other planner wrappers");
        assertTrue(hookSource.contains("original.call("),
                "tracking must invoke the next operation in the MixinExtras chain");
        assertFalse(hookSource.contains("service.beginCraftingCalculation("),
                "tracking must not bypass another planner by calling the service directly");
    }

    @Test
    void confirmScreenAndMenuHooksComposeWithoutFragileOrdinals() throws Exception {
        String screenSource = Files.readString(Path.of(
                "src/main/java/com/moakiee/thunderbolt/mixin/ae2/client/CraftConfirmScreenMixin.java"));
        assertFalse(screenSource.contains("ordinal ="),
                "CraftConfirmScreenMixin should match by text id and GuiText instance rather than ordinal");
        assertTrue(screenSource.contains("AEBaseScreen.TEXT_ID_DIALOG_TITLE.equals(id)"));
        assertTrue(screenSource.contains("text == GuiText.ConfirmCraftCpuStatus"));

        String menuSource = Files.readString(Path.of(
                "src/main/java/com/moakiee/thunderbolt/mixin/ae2/crafting/CraftConfirmMenuMixin.java"));
        assertTrue(menuSource.contains("method = \"goBack\""));
        assertTrue(menuSource.contains("CraftAmountMenu;open"));
        assertTrue(menuSource.contains("method = \"replan\""));
        assertTrue(menuSource.contains("@WrapMethod(method = \"cpuMatches\")"));
    }
}
