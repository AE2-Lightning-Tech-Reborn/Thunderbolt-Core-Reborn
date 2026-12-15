package com.moakiee.thunderbolt.api.client;

import java.util.function.Consumer;

import appeng.client.gui.AEBaseScreen;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.renderer.Rect2i;

/** Native AE2 widget layout bridge for a dialog whose visible height changes. */
public interface ScreenWidgetLayout {
    void thunderbolt$populate(Consumer<AbstractWidget> addWidget, Rect2i bounds, AEBaseScreen<?> screen);
}
