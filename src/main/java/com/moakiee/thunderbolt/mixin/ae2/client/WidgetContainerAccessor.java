package com.moakiee.thunderbolt.mixin.ae2.client;

import java.util.function.Consumer;

import appeng.client.gui.AEBaseScreen;
import appeng.client.gui.WidgetContainer;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.renderer.Rect2i;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Repositions native AE2 widgets when the algorithm dialog changes its visible height. */
@Mixin(value = WidgetContainer.class, remap = false)
public interface WidgetContainerAccessor extends com.moakiee.thunderbolt.api.client.ScreenWidgetLayout {
    @Override
    @Invoker("populateScreen")
    void thunderbolt$populate(Consumer<AbstractWidget> addWidget, Rect2i bounds, AEBaseScreen<?> screen);
}
