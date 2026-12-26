package com.moakiee.thunderbolt.mixin.ae2.storage;

import appeng.me.storage.MEInventoryHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(MEInventoryHandler.class)
public interface MEInventoryHandlerAccessor {
    @Accessor("filterAvailableContents")
    boolean thunderbolt$filtersAvailableContents();
}
