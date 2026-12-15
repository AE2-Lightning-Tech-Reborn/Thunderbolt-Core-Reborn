package com.moakiee.thunderbolt.core.crafting.algorithm.client;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import java.util.List;
import appeng.client.gui.widgets.AE2Button;
import appeng.client.gui.widgets.AETextField;
import appeng.client.gui.widgets.ToggleButton;
import com.moakiee.thunderbolt.core.crafting.algorithm.menu.AutoLoopSettings;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;

import appeng.client.gui.AEBaseScreen;
import appeng.util.Icon;
import appeng.client.gui.implementations.AESubScreen;
import appeng.client.gui.style.BackgroundGenerator;
import appeng.client.gui.style.Blitter;
import appeng.client.gui.style.PaletteColor;
import appeng.client.gui.style.ScreenStyle;
import appeng.client.gui.widgets.TabButton;
import appeng.core.network.serverbound.SwitchGuisPacket;
import appeng.menu.implementations.PriorityMenu;

import com.moakiee.thunderbolt.core.crafting.algorithm.menu.CraftingAlgorithmProviderMenu;

/**
 * Secondary provider screen for selecting the crafting planning algorithm. Driven by the AE2 screen-style system
 * (see assets/ae2/screens/thunderbolt/crafting_algorithm_provider.json) so it visually matches native AE2 dialogs.
 */
public final class CraftingAlgorithmProviderScreen
        extends AEBaseScreen<CraftingAlgorithmProviderMenu> {

    /** AE2 text-field sprite, reused as the recessed display behind the selected algorithm name. */
    private static final Blitter NAME_FIELD = Blitter.texture("guis/text_field.png", 128, 128);
    /** Vertical offset of the non-editable field variant inside text_field.png. */
    private static final int FIELD_VARIANT_V = 12;
    private static final int FIELD_HEIGHT = 12;

    // Selector row layout in dialog-local coordinates, kept in sync with the style JSON.
    private static final int FIELD_LEFT = 34;
    private static final int FIELD_RIGHT = 184;
    private static final int FIELD_TOP = 26;
    private static final int FIELD_PADDING = 4;
    /** Never shrink the algorithm name below this factor; longer names are ellipsized instead. */
    private static final float MIN_NAME_SCALE = 0.6f;
    private static final String ELLIPSIS = "…";

    static final class LoopLayout {
        static final int COMPACT_HEIGHT = 94;
        static final int WARNING_TOP = 64;

        static float warningScale(int lines, int spacing) {
            // Reserve three pixels above the confirmation buttons.
            return Math.min(1f, (115f - WARNING_TOP) / Math.max(1, lines * spacing));
        }
    }

    private boolean confirming;
    private AE2Button accept;
    private AE2Button cancel;
    private ToggleButton autoLoop;
    private AE2Button seedMode;
    private AETextField seedLimit;
    private boolean syncing;
    private int dialogHeight;

    public CraftingAlgorithmProviderScreen(
            CraftingAlgorithmProviderMenu menu, Inventory inventory, Component title, ScreenStyle style) {
        super(menu, inventory, title, style);
        dialogHeight = imageHeight;

        // Keep the host-provided dialog title instead of a hardcoded label
        setTextContent(TEXT_ID_DIALOG_TITLE, title);

        widgets.add("previousAlgorithm", new TabButton(
                Icon.ARROW_LEFT,
                Component.translatable("gui.thunderbolt.algorithm_provider.previous"),
                ignored -> sendButton(CraftingAlgorithmProviderMenu.PREVIOUS_ALGORITHM)));
        widgets.add("nextAlgorithm", new TabButton(
                Icon.ARROW_RIGHT,
                Component.translatable("gui.thunderbolt.algorithm_provider.next"),
                ignored -> sendButton(CraftingAlgorithmProviderMenu.NEXT_ALGORITHM)));

        AESubScreen.addBackButton(menu, "back", widgets);

        widgets.add("openPriority", new TabButton(
                Icon.PRIORITY,
                Component.translatable("gui.thunderbolt.algorithm_provider.selection_priority"),
                ignored -> ClientPacketDistributor.sendToServer(
                        SwitchGuisPacket.openSubMenu(PriorityMenu.TYPE))));
        if (menu.getHost() instanceof AutoLoopSettings.Host) addLoopControls();
    }

    private Component loopText(String key, Object... args) {
        var host = (AutoLoopSettings.Host) menu.getHost();
        return Component.translatable(host.autoLoopTranslationPrefix() + key, args);
    }

    private void confirmLoop(boolean show) {
        confirming = show;
        setFocused(null);
        updateLoopControls();
    }

    @Override
    public boolean keyPressed(net.minecraft.client.input.KeyEvent event) {
        if (confirming && event.isEscape()) {
            confirmLoop(false);
            return true;
        }
        return super.keyPressed(event);
    }

    private void addLoopControls() {
        autoLoop = new ToggleButton(Icon.REDSTONE_ON, Icon.REDSTONE_OFF, enabled -> {
            if (enabled) confirmLoop(true);
            else menu.setAutoLoop(false);
        });
        autoLoop.setTooltipOn(List.of(loopText("toggle"), loopText("hint")));
        autoLoop.setTooltipOff(List.of(loopText("toggle"), loopText("hint")));
        widgets.add("autoLoop", autoLoop);
        accept = widgets.addButton("confirmAutoLoop", loopText("accept"), () -> {
            if (confirming && menu.showAutoLoop()) menu.setAutoLoop(true);
            confirmLoop(false);
        });
        cancel = widgets.addButton("cancelAutoLoop", Component.translatable("gui.cancel"), () -> confirmLoop(false));
        seedMode = widgets.addButton("seedMode", Component.empty(), () -> menu.setSmartSeeds(!menu.smartSeeds()));
        seedMode.setTooltip(net.minecraft.client.gui.components.Tooltip.create(loopText("mode_hint")));
        seedLimit = widgets.addTextField("seedLimit");
        seedLimit.setBordered(false);
        seedLimit.setMaxLength(5);
        seedLimit.setResponder(text -> {
            if (syncing || text.isEmpty()) return;
            if (!text.matches("[1-9][0-9]{0,4}") || Integer.parseInt(text) > AutoLoopSettings.MAX) {
                syncing = true;
                seedLimit.setValue(Integer.toString(menu.seedLimit()));
                syncing = false;
                return;
            }
            menu.setSeedLimit(Integer.parseInt(text));
        });
        seedLimit.setTooltipMessage(List.of(loopText("limit_hint")));
        updateLoopControls();
    }

    private void updateLoopControls() {
        if (autoLoop == null) return;
        if (!menu.showAutoLoop() || menu.autoLoopEnabled()) confirming = false;
        accept.visible = cancel.visible = confirming;
        boolean visible = menu.showAutoLoop() && !confirming;
        autoLoop.visible = seedMode.visible = visible;
        seedLimit.visible = visible && !menu.smartSeeds();
        if (!seedLimit.visible && seedLimit.isFocused()) setFocused(null);
        if (!visible) return;
        seedMode.setMessage(loopText(menu.smartSeeds() ? "smart" : "manual"));
        autoLoop.setState(menu.autoLoopEnabled());
        String value = Integer.toString(menu.seedLimit());
        if (!seedLimit.isFocused() && !value.equals(seedLimit.getValue())) {
            syncing = true;
            seedLimit.setValue(value);
            syncing = false;
        }
    }

    private void sendButton(int id) {
        if (minecraft != null && minecraft.gameMode != null) {
            minecraft.gameMode.handleInventoryButtonClick(menu.containerId, id);
        }
    }

    @Override
    public void drawBG(GuiGraphicsExtractor guiGraphics, int offsetX, int offsetY, int mouseX, int mouseY,
            float partialTicks) {
        if (!menu.showAutoLoop() && style.getGeneratedBackground() != null) {
            BackgroundGenerator.draw(imageWidth, dialogHeight, guiGraphics, offsetX, offsetY);
        } else {
            super.drawBG(guiGraphics, offsetX, offsetY, mouseX, mouseY, partialTicks);
        }

        // Recessed display field behind the algorithm name, tiled from AE2's text-field sprite.
        // The sprite band is only 128px wide, so the (uniform) inner column is stretched to fill
        // fields wider than that, otherwise a gap would show between the middle and the right cap.
        int left = offsetX + FIELD_LEFT;
        int right = offsetX + FIELD_RIGHT;
        int top = offsetY + FIELD_TOP;
        NAME_FIELD.src(0, FIELD_VARIANT_V, 1, FIELD_HEIGHT).dest(left, top).blit(guiGraphics);
        NAME_FIELD.src(1, FIELD_VARIANT_V, 1, FIELD_HEIGHT)
                .dest(left + 1, top, right - left - 2, FIELD_HEIGHT)
                .blit(guiGraphics);
        NAME_FIELD.src(127, FIELD_VARIANT_V, 1, FIELD_HEIGHT).dest(right - 1, top).blit(guiGraphics);
    }

    @Override
    public void drawFG(GuiGraphicsExtractor guiGraphics, int offsetX, int offsetY, int mouseX, int mouseY) {
        // Note: the pose is already translated by (leftPos, topPos) here, so draw in dialog-local coordinates
        int ink = style.getColor(PaletteColor.DEFAULT_TEXT_COLOR).toARGB();
        if (confirming) {
            guiGraphics.text(font, loopText("confirm"), 10, 52, 0xFF873100, false);
            var lines = font.split(loopText("warning"), 198);
            int spacing = font.lineHeight + 1;
            float scale = LoopLayout.warningScale(lines.size(), spacing);
            var pose = guiGraphics.pose();
            pose.pushMatrix();
            pose.translate(10, LoopLayout.WARNING_TOP);
            pose.scale(scale, scale);
            for (int i = 0; i < lines.size(); i++) {
                guiGraphics.text(font, lines.get(i), 0, i * spacing, ink, false);
            }
            pose.popMatrix();
        } else if (menu.showAutoLoop()) {
            guiGraphics.horizontalLine(10, 207, 89, 0x550F143B);
            guiGraphics.horizontalLine(10, 207, 90, 0x88FFFFFF);
            guiGraphics.text(font, loopText("toggle"), 10, 100, ink, false);
            var state = Component.translatable(menu.autoLoopEnabled() ? "options.on" : "options.off");
            guiGraphics.text(font, state, 184 - font.width(state), 100,
                    menu.autoLoopEnabled() ? 0xFF175C38 : ink, false);
            guiGraphics.text(font, loopText("limit"), 10, 124, ink, false);
        }
        var name = menu.selectedAlgorithmName().getString();
        int maxWidth = FIELD_RIGHT - FIELD_LEFT - 2 * FIELD_PADDING;
        int color = style.getColor(PaletteColor.TEXTFIELD_TEXT).toARGB();

        // Shrink to fit; if even the minimum scale is not enough, ellipsize the text instead
        float scale = Math.min(1.0f, (float) maxWidth / font.width(name));
        if (scale < MIN_NAME_SCALE) {
            scale = MIN_NAME_SCALE;
            int avail = (int) (maxWidth / scale) - font.width(ELLIPSIS);
            name = font.plainSubstrByWidth(name, avail) + ELLIPSIS;
        }

        int centerX = (FIELD_LEFT + FIELD_RIGHT) / 2;
        // Keep the (possibly scaled) name vertically centered inside the 12px field
        float textY = FIELD_TOP + 2 + (font.lineHeight * (1.0f - scale)) / 2.0f;

        var pose = guiGraphics.pose();
        pose.pushMatrix();
        pose.translate(centerX, textY);
        pose.scale(scale, scale);
        guiGraphics.centeredText(font, name, 0, 0, color);
        pose.popMatrix();
    }

    @Override
    protected void updateBeforeRender() {
        super.updateBeforeRender();
        // Keep the selector row stationary when switching algorithms.
        if (style.getGeneratedBackground() != null) {
            int expectedHeight = menu.showAutoLoop()
                    ? style.getGeneratedBackground().getHeight() : LoopLayout.COMPACT_HEIGHT;
            if (dialogHeight != expectedHeight) {
                dialogHeight = expectedHeight;
                topPos = (height - dialogHeight) / 2;
                clearWidgets();
                ((com.moakiee.thunderbolt.api.client.ScreenWidgetLayout) (Object) widgets)
                        .thunderbolt$populate(this::addRenderableWidget,
                        new net.minecraft.client.renderer.Rect2i(leftPos, topPos, imageWidth, dialogHeight), this);
            }
        }
        updateLoopControls();
        if (confirming) {
            setTextContent("availability", Component.empty());
            setTextContent("algorithm_priority", Component.empty());
            setTextContent("player_priority", Component.empty());
            return;
        }

        setTextContent("availability", Component.translatable(menu.selectedAlgorithmIsPublic()
                ? "gui.thunderbolt.algorithm_provider.public"
                : "gui.thunderbolt.algorithm_provider.provider_required"));
        setTextContent("algorithm_priority", algorithmPriorityText());
        setTextContent("player_priority", Component.translatable(
                "gui.thunderbolt.algorithm_provider.player_priority", menu.priority()));
    }

    private Component algorithmPriorityText() {
        if (menu.selectedAlgorithmIsVanilla()) {
            return Component.translatable(
                    "gui.thunderbolt.algorithm_provider.algorithm_priority.vanilla");
        } else if (menu.selectedAlgorithmIsKnown()) {
            return Component.translatable(
                    "gui.thunderbolt.algorithm_provider.algorithm_priority",
                    menu.selectedAlgorithmPriority());
        }
        return Component.translatable(
                "gui.thunderbolt.algorithm_provider.algorithm_priority.unknown");
    }
}
