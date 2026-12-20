package com.moakiee.thunderbolt.core.crafting.planner;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.ICraftingService;
import appeng.api.networking.storage.IStorageService;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.AEKeyType;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.inv.NetworkCraftingSimulationState;

import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot;
import com.moakiee.thunderbolt.core.crafting.support.CraftingProviderRevision;

/** In-memory AE2 patterns and storage shared by the adapter tests and the quantity oracle. */
final class FastPlannerFixtures {
    static {
        com.moakiee.thunderbolt.test.MinecraftTestBootstrap.ensureInitialized();
    }

    private FastPlannerFixtures() {}

    static class AttemptContext implements PlanningAttemptContext {
        boolean planning;
        int planningCalls;
        long deadline = Long.MAX_VALUE;

        @Override public long deadlineNanos() { return deadline; }
        @Override public void checkpoint() {}
        @Override public void report(PlanningDiagnosticSnapshot snapshot) {
            planning = "planning".equals(snapshot.phase());
            if (planning) planningCalls++;
        }
    }

    static NetworkCraftingSimulationState network(AEKey raw, long amount) {
        var stock = new KeyCounter();
        stock.add(raw, amount);
        return network(stock);
    }

    static NetworkCraftingSimulationState network(KeyCounter stock) {
        var state = new NetworkCraftingSimulationState(storage(stock), null);
        try {
            var list = NetworkCraftingSimulationState.class.getDeclaredField("list");
            list.setAccessible(true);
            ((KeyCounter) list.get(state)).addAll(stock);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        return state;
    }

    static IStorageService storage(KeyCounter stock) {
        return (IStorageService) Proxy.newProxyInstance(IStorageService.class.getClassLoader(),
                new Class<?>[] {IStorageService.class}, (proxy, method, args) -> {
                    if ("getCachedInventory".equals(method.getName())) return stock;
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    static ICraftingService service(Map<AEKey, List<IPatternDetails>> patterns, Set<AEKey> emittable) {
        var map = new HashMap<>(patterns);
        return (ICraftingService) Proxy.newProxyInstance(
                FastPlannerFixtures.class.getClassLoader(),
                new Class<?>[] {ICraftingService.class, CraftingProviderRevision.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "thunderbolt$getCraftingProviderRevision" -> 1L;
                    case "getCraftingFor" -> map.getOrDefault(args[0], List.of());
                    case "getCraftables" -> map.keySet();
                    case "canEmitFor" -> emittable.contains(args[0]);
                    case "getFuzzyCraftable" -> null;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    record FakePattern(AEKey output, IInput[] inputs) implements IPatternDetails {
        @Override public AEItemKey getDefinition() { return null; }
        @Override public IInput[] getInputs() { return inputs; }
        @Override public GenericStack[] getOutputs() { return new GenericStack[] { new GenericStack(output, 1) }; }
    }

    record FakeInput(AEKey remainder, long multiplier, GenericStack... possible) implements IPatternDetails.IInput {
        FakeInput(long multiplier, GenericStack... possible) { this(null, multiplier, possible); }
        @Override public GenericStack[] getPossibleInputs() { return possible; }
        @Override public long getMultiplier() { return multiplier; }
        @Override public boolean isValid(AEKey key, Level level) {
            for (GenericStack stack : possible) {
                if (stack.what().equals(key)) return true;
            }
            return false;
        }
        @Override public AEKey getRemainingKey(AEKey template) { return remainder; }
    }

    static final class TestKey extends AEKey {
        private static final TestKeyType TYPE = new TestKeyType();
        private final String id;

        TestKey(String id) { this.id = id; }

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
        @Override public void writeToPacket(FriendlyByteBuf data) {}
        @Override protected Component computeDisplayName() { return Component.literal(id); }
        @Override public void addDrops(long amount, List<ItemStack> drops, Level level, BlockPos pos) {}
        @Override public boolean equals(Object obj) { return obj instanceof TestKey other && id.equals(other.id); }
        @Override public int hashCode() { return Objects.hash(id); }
    }

    private static final class TestKeyType extends AEKeyType {
        private TestKeyType() {
            super(new ResourceLocation("thunderbolt_test", "exact_tag_key"),
                    TestKey.class, Component.literal("exact tag key"));
        }
        @Override public AEKey loadKeyFromTag(CompoundTag tag) { return null; }
        @Override public AEKey readFromPacket(FriendlyByteBuf input) { return null; }
    }
}
