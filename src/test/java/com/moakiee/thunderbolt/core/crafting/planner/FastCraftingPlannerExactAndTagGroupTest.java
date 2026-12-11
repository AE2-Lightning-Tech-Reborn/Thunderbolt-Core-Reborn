package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

import appeng.api.config.Actionable;
import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.ICraftingService;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.AEKeyType;
import appeng.api.stacks.GenericStack;
import appeng.crafting.inv.ChildCraftingSimulationState;
import appeng.crafting.inv.ListCraftingInventory;

import com.moakiee.thunderbolt.ae2.crafting.ExactPlanReports;
import com.moakiee.thunderbolt.core.crafting.support.CraftingProviderRevision;

import org.junit.jupiter.api.Test;

class FastCraftingPlannerExactAndTagGroupTest {

    @Test
    void saturatedAmountShortCircuitsDirectlyToExactPreviewForBothSimulateModes() {
        AEKey target = new TestKey("sat-target");
        AEKey mid = new TestKey("sat-mid");
        AEKey raw = new TestKey("sat-raw");
        AEKey emittable = new TestKey("sat-emit");
        var pTarget = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(mid, 2)),
                new FakeInput(1, new GenericStack(emittable, 3))});
        var pMid = new FakePattern(mid, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(raw, 4))});
        var patterns = Map.<AEKey, List<IPatternDetails>>of(target, List.of(pTarget), mid, List.of(pMid));
        var service = service(patterns, Set.of(emittable));

        var inventory = new ListCraftingInventory(key -> {});
        inventory.insert(mid, 10, Actionable.MODULATE);
        inventory.insert(raw, 100, Actionable.MODULATE);
        inventory.insert(emittable, 5, Actionable.MODULATE);
        var network = new ChildCraftingSimulationState(inventory);

        for (long requested : new long[] {Sat.SAT, Long.MAX_VALUE}) {
            for (boolean simulate : new boolean[] {false, true}) {
                var attempt = FastCraftingPlanner.tryAttempt(service, network, null, target, requested, simulate);
                assertTrue(attempt.handled());
                assertNotNull(attempt.plan());
                assertTrue(attempt.plan().simulation());
                assertEquals(requested, attempt.plan().finalOutput().amount());
                assertTrue(attempt.plan().patternTimes().isEmpty());

                var report = ExactPlanReports.get(attempt.plan());
                assertNotNull(report);
                BigInteger req = BigInteger.valueOf(requested);
                BigInteger expectedMidNeeded = req.multiply(BigInteger.TWO).subtract(BigInteger.TEN);
                BigInteger expectedRawMissing = expectedMidNeeded.multiply(BigInteger.valueOf(4))
                        .subtract(BigInteger.valueOf(100));
                assertEquals(expectedRawMissing, report.entries().get(raw).missing());
                assertEquals(BigInteger.valueOf(100), report.entries().get(raw).stored());
                assertEquals(BigInteger.TEN, report.entries().get(mid).stored());
                assertEquals(req.multiply(BigInteger.valueOf(3)), report.entries().get(emittable).stored());
            }
        }
    }

    @Test
    void largeMultiplierFuzzySlotMixesBeyondSixtyFourPartitionLimit() {
        AEKey target = new TestKey("mix-chest");
        AEKey p0 = new TestKey("plank-0");
        AEKey p1 = new TestKey("plank-1");
        AEKey p2 = new TestKey("plank-2");
        AEKey p3 = new TestKey("plank-3");
        // Single craft consumes 200 planks in one slot (multiplier=200), satisfied only by 50+50+50+50 mix.
        var slot = new FakeInput(200,
                new GenericStack(p0, 1), new GenericStack(p1, 1),
                new GenericStack(p2, 1), new GenericStack(p3, 1));
        var pattern = new FakePattern(target, new IPatternDetails.IInput[] {slot});
        var inventory = new ListCraftingInventory(key -> {});
        inventory.insert(p0, 50, Actionable.MODULATE);
        inventory.insert(p1, 50, Actionable.MODULATE);
        inventory.insert(p2, 50, Actionable.MODULATE);
        inventory.insert(p3, 50, Actionable.MODULATE);

        var attempt = FastCraftingPlanner.tryAttempt(
                service(Map.of(target, List.of(pattern)), Set.of()),
                new ChildCraftingSimulationState(inventory), null, target, 1, false);
        assertTrue(attempt.handled());
        assertNotNull(attempt.plan());
        assertFalse(attempt.plan().simulation());
        assertTrue(attempt.plan().missingItems().isEmpty());
        assertEquals(1L, attempt.plan().patternTimes().get(pattern));
        assertEquals(50L, attempt.plan().usedItems().get(p0));
        assertEquals(50L, attempt.plan().usedItems().get(p1));
        assertEquals(50L, attempt.plan().usedItems().get(p2));
        assertEquals(50L, attempt.plan().usedItems().get(p3));
        assertEquals(4, attempt.plan().usedItems().size());
    }

    @Test
    void multiSlotFourByFourFuzzyRecipeAvoidsTruncationAndSolvesScarceLastCandidateCombination() {
        AEKey target = new TestKey("quad-fuzzy");
        var slots = new IPatternDetails.IInput[4];
        var inventory = new ListCraftingInventory(key -> {});
        AEKey[] expectedUsed = new AEKey[4];
        for (int s = 0; s < 4; s++) {
            var cands = new GenericStack[4];
            for (int c = 0; c < 4; c++) {
                AEKey k = new TestKey("qf-s" + s + "-c" + c);
                cands[c] = new GenericStack(k, 1);
                // Only the last candidate (index 3) has stock -> Cartesian rank index 255 > 64 truncation.
                if (c == 3) {
                    inventory.insert(k, 3, Actionable.MODULATE);
                    expectedUsed[s] = k;
                }
            }
            slots[s] = new FakeInput(1, cands);
        }
        var pattern = new FakePattern(target, slots);
        var attempt = FastCraftingPlanner.tryAttempt(
                service(Map.of(target, List.of(pattern)), Set.of()),
                new ChildCraftingSimulationState(inventory), null, target, 3, false);
        assertTrue(attempt.handled());
        assertNotNull(attempt.plan());
        assertFalse(attempt.plan().simulation());
        assertTrue(attempt.plan().missingItems().isEmpty());
        assertEquals(3L, attempt.plan().patternTimes().get(pattern));
        for (int s = 0; s < 4; s++) {
            assertEquals(3L, attempt.plan().usedItems().get(expectedUsed[s]));
        }
    }

    @Test
    void wideTagGroupCompetesHonestlyWithExactSlotAndProjectsShortageToPhysicalKey() {
        AEKey target = new TestKey("tag-compete-target");
        AEKey exact = new TestKey("metal-0");
        var cands = new GenericStack[6];
        cands[0] = new GenericStack(exact, 1);
        for (int i = 1; i < 6; i++) {
            cands[i] = new GenericStack(new TestKey("metal-" + i), 1);
        }
        // Pattern needs 1 exact metal-0 plus 1 from 6-candidate tag containing metal-0.
        var pattern = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(exact, 1)),
                new FakeInput(1, cands)});
        var inventory = new ListCraftingInventory(key -> {});
        // Only 1 metal-0 total: must NOT double-spend metal-0 for both slots.
        inventory.insert(exact, 1, Actionable.MODULATE);

        var attempt = FastCraftingPlanner.tryAttempt(
                service(Map.of(target, List.of(pattern)), Set.of()),
                new ChildCraftingSimulationState(inventory), null, target, 1, true);
        assertTrue(attempt.handled());
        assertNotNull(attempt.plan());
        assertTrue(attempt.plan().simulation());
        assertFalse(attempt.plan().missingItems().isEmpty());
        for (var entry : attempt.plan().missingItems()) {
            assertFalse(IdOnlyInputGroups.isGroup(entry.getKey()),
                    "virtual tag group key must never leak into exported missingItems");
        }
    }

    @Test
    void statefulOrNonUniformFuzzySlotsSafelyFallBackWithoutTagGroupCollapse() {
        AEKey target = new TestKey("nonuniform-target");
        AEKey a = new TestKey("nu-a");
        AEKey b = new TestKey("nu-b");
        AEKey empty = new TestKey("nu-empty");
        // Non-uniform amounts (2 of a OR 1 of b) with multiplier 2.
        var nonUniformSlot = new FakeInput(2, new GenericStack(a, 2), new GenericStack(b, 1));
        var pNonUniform = new FakePattern(target, new IPatternDetails.IInput[] {nonUniformSlot});
        var inv1 = new ListCraftingInventory(key -> {});
        inv1.insert(a, 2, Actionable.MODULATE);
        inv1.insert(b, 1, Actionable.MODULATE);
        var attempt1 = FastCraftingPlanner.tryAttempt(
                service(Map.of(target, List.of(pNonUniform)), Set.of()),
                new ChildCraftingSimulationState(inv1), null, target, 1, false);
        assertTrue(attempt1.handled());
        assertNotNull(attempt1.plan());
        assertFalse(attempt1.plan().simulation());
        assertEquals(2L, attempt1.plan().usedItems().get(a));
        assertEquals(1L, attempt1.plan().usedItems().get(b));

        // Container-returning fuzzy slot (has remaining key).
        var returningSlot = new IPatternDetails.IInput() {
            private final GenericStack[] possible = {new GenericStack(a, 1), new GenericStack(b, 1)};
            @Override public GenericStack[] getPossibleInputs() { return possible; }
            @Override public long getMultiplier() { return 2; }
            @Override public boolean isValid(AEKey key, Level level) { return a.equals(key) || b.equals(key); }
            @Override public AEKey getRemainingKey(AEKey template) { return a.equals(template) ? empty : null; }
        };
        var pReturning = new FakePattern(target, new IPatternDetails.IInput[] {returningSlot});
        var inv2 = new ListCraftingInventory(key -> {});
        inv2.insert(a, 1, Actionable.MODULATE);
        inv2.insert(b, 1, Actionable.MODULATE);
        var attempt2 = FastCraftingPlanner.tryAttempt(
                service(Map.of(target, List.of(pReturning)), Set.of()),
                new ChildCraftingSimulationState(inv2), null, target, 1, false);
        assertTrue(attempt2.handled());
        assertNotNull(attempt2.plan());
        assertFalse(attempt2.plan().simulation());
        assertEquals(1L, attempt2.plan().usedItems().get(a));
        assertEquals(1L, attempt2.plan().usedItems().get(b));
    }

    private static ICraftingService service(Map<AEKey, List<IPatternDetails>> patterns, Set<AEKey> emittable) {
        var map = new HashMap<>(patterns);
        return (ICraftingService) Proxy.newProxyInstance(
                FastCraftingPlannerExactAndTagGroupTest.class.getClassLoader(),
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

    private record FakePattern(AEKey output, IInput[] inputs) implements IPatternDetails {
        @Override public AEItemKey getDefinition() { return null; }
        @Override public IInput[] getInputs() { return inputs; }
        @Override public List<GenericStack> getOutputs() { return List.of(new GenericStack(output, 1)); }
    }

    private record FakeInput(long multiplier, GenericStack... possible) implements IPatternDetails.IInput {
        @Override public GenericStack[] getPossibleInputs() { return possible; }
        @Override public long getMultiplier() { return multiplier; }
        @Override public boolean isValid(AEKey key, Level level) {
            for (GenericStack stack : possible) {
                if (stack.what().equals(key)) return true;
            }
            return false;
        }
        @Override public AEKey getRemainingKey(AEKey template) { return null; }
    }

    private static final class TestKey extends AEKey {
        private static final TestKeyType TYPE = new TestKeyType();
        private final String id;

        private TestKey(String id) { this.id = id; }

        @Override public AEKeyType getType() { return TYPE; }
        @Override public AEKey dropSecondary() { return this; }
        @Override public CompoundTag toTag(net.minecraft.core.HolderLookup.Provider registries) {
            var tag = new CompoundTag();
            tag.putString("id", id);
            return tag;
        }
        @Override public Object getPrimaryKey() { return id; }
        @Override public ResourceLocation getId() {
            return ResourceLocation.fromNamespaceAndPath("thunderbolt_test", id);
        }
        @Override public void writeToPacket(RegistryFriendlyByteBuf data) {}
        @Override protected Component computeDisplayName() { return Component.literal(id); }
        @Override public void addDrops(long amount, List<ItemStack> drops, Level level, BlockPos pos) {}
        @Override public boolean hasComponents() { return false; }
        @Override public boolean equals(Object obj) { return obj instanceof TestKey other && id.equals(other.id); }
        @Override public int hashCode() { return Objects.hash(id); }
    }

    private static final class TestKeyType extends AEKeyType {
        private TestKeyType() {
            super(ResourceLocation.fromNamespaceAndPath("thunderbolt_test", "exact_tag_key"),
                    TestKey.class, Component.literal("exact tag key"));
        }
        @Override public MapCodec<? extends AEKey> codec() { return null; }
        @Override public AEKey readFromPacket(RegistryFriendlyByteBuf input) { return null; }
    }
}
