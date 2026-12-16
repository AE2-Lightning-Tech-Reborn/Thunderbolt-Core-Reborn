package com.moakiee.thunderbolt.ae2;

import appeng.api.stacks.AEKeyType;
import appeng.api.stacks.AEKeyTypes;
import appeng.api.stacks.AEKeyTypesInternal;
import com.mojang.serialization.Lifecycle;
import net.minecraft.core.MappedRegistry;

/** AE2 memoizes the key codec, so all serialization tests must keep the same registry. */
public final class TestKeyRegistry {
    private TestKeyRegistry() {}

    public static synchronized void ensureInitialized(AEKeyType... additionalTypes) {
        try {
            AEKeyTypesInternal.getRegistry();
        } catch (IllegalStateException uninitialized) {
            AEKeyTypesInternal.setRegistry(new MappedRegistry<>(AEKeyType.REGISTRY_KEY, Lifecycle.stable(), false));
            AEKeyTypes.register(AEKeyType.items());
            AEKeyTypes.register(AEKeyType.fluids());
        }
        var registry = AEKeyTypesInternal.getRegistry();
        for (var type : additionalTypes) {
            if (registry.get(type.getId()).map(holder -> holder.value()).orElse(null) != type) AEKeyTypes.register(type);
        }
    }
}
