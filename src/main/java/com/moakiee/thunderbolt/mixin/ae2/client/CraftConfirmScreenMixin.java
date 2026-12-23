package com.moakiee.thunderbolt.mixin.ae2.client;

import java.util.Arrays;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import appeng.client.gui.AEBaseScreen;
import appeng.client.gui.me.crafting.CraftConfirmScreen;
import appeng.core.localization.GuiText;
import appeng.menu.me.crafting.CraftConfirmMenu;
import appeng.menu.me.crafting.CraftingPlanSummary;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import com.moakiee.thunderbolt.ae2.crafting.ExactAmountFormatter;
import com.moakiee.thunderbolt.ae2.crafting.ExactPlanReports;
import com.moakiee.thunderbolt.api.crafting.CraftingRequestMenu;
import com.moakiee.thunderbolt.core.crafting.algorithm.menu.CraftingAlgorithmNameMenu;

/** Customizes confirmation screen title, preview status, and infinite CPU storage formatting. */
@Mixin(value = CraftConfirmScreen.class, remap = false)
public abstract class CraftConfirmScreenMixin {
    @WrapOperation(
            method = "updateBeforeRender",
            at = @At(
                    value = "INVOKE",
                    target = "Lappeng/client/gui/me/crafting/CraftConfirmScreen;"
                            + "setTextContent(Ljava/lang/String;"
                            + "Lnet/minecraft/network/chat/Component;)V"))
    private void thunderbolt$customizeConfirmationText(
            CraftConfirmScreen screen,
            String id,
            Component content,
            Operation<Void> original) {
        var menu = screen.getMenu();
        if (AEBaseScreen.TEXT_ID_DIALOG_TITLE.equals(id)) {
            content = thunderbolt$appendAlgorithmName(menu, content);
        } else if ("cpu_status".equals(id)) {
            content = thunderbolt$confirmationStatus(
                    menu.getPlan(),
                    content,
                    menu instanceof CraftingRequestMenu request ? request.thunderbolt$getRequestError() : null);
        }
        original.call(screen, id, content);
    }

    @WrapOperation(
            method = "updateBeforeRender",
            at = @At(
                    value = "INVOKE",
                    target = "Lappeng/core/localization/GuiText;"
                            + "text([Ljava/lang/Object;)Lnet/minecraft/network/chat/MutableComponent;"))
    private MutableComponent thunderbolt$formatInfiniteCpuStorage(
            GuiText text, Object[] args, Operation<MutableComponent> original) {
        if (text == GuiText.ConfirmCraftCpuStatus
                && args.length > 0
                && args[0] instanceof Long storage
                && storage == Long.MAX_VALUE) {
            args = Arrays.copyOf(args, args.length);
            args[0] = "∞";
        }
        return original.call(text, args);
    }

    @Unique
    private static Component thunderbolt$appendAlgorithmName(CraftConfirmMenu menu, Component title) {
        return thunderbolt$formatConfirmTitle(
                menu.getPlan(),
                menu instanceof CraftingAlgorithmNameMenu extension
                        ? extension.thunderbolt$getCraftingAlgorithmName()
                        : Component.empty(),
                title);
    }

    @Unique
    private static Component thunderbolt$formatConfirmTitle(
            CraftingPlanSummary plan, Component algorithmName, Component title) {
        var report = ExactPlanReports.get(plan);
        if (report != null) {
            return GuiText.BytesUsed.text(ExactAmountFormatter.compact(report.bytes(), 1));
        }
        if (algorithmName != null && !algorithmName.getString().isEmpty()) {
            return Component.translatable(
                    "gui.thunderbolt.crafting_plan.algorithm", title, algorithmName);
        }
        return title;
    }

    @Unique
    private static Component thunderbolt$confirmationStatus(CraftingPlanSummary plan, Component status, Component error) {
        if (!ExactPlanReports.isPreview(plan)) return status;
        // The menu can send its specific reason one update after the preview packet.
        if (error != null && !error.getString().isEmpty()) return error;
        return Component.translatable("gui.thunderbolt.exact_plan.preview");
    }
}
