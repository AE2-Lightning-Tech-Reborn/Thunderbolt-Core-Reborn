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
import appeng.api.stacks.KeyCounter;
import appeng.crafting.execution.CraftingCpuHelper;
import appeng.crafting.inv.ChildCraftingSimulationState;
import appeng.crafting.inv.ListCraftingInventory;

import com.moakiee.thunderbolt.ae2.crafting.ExactPlanReports;
import com.moakiee.thunderbolt.core.crafting.support.CraftingProviderRevision;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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
    void unequalAmountsKeepTheConcreteChoice() {
        AEKey target = new TestKey("nonuniform-target");
        AEKey a = new TestKey("nu-a");
        AEKey b = new TestKey("nu-b");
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
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 3})
    void differentRemaindersKeepTheConcreteChoice(long bundle) {
        AEKey target = new TestKey("variable-return");
        AEKey filled = new TestKey("filled");
        AEKey loose = new TestKey("loose");
        AEKey empty = new TestKey("empty");
        var returningSlot = new IPatternDetails.IInput() {
            private final GenericStack[] possible = {new GenericStack(filled, bundle), new GenericStack(loose, 1)};
            @Override public GenericStack[] getPossibleInputs() { return possible; }
            @Override public long getMultiplier() { return 2; }
            @Override public boolean isValid(AEKey key, Level level) { return filled.equals(key) || loose.equals(key); }
            @Override public AEKey getRemainingKey(AEKey template) { return filled.equals(template) ? empty : null; }
        };
        var returning = new FakePattern(target, new IPatternDetails.IInput[] {returningSlot});
        var inventory = new ListCraftingInventory(key -> {});
        inventory.insert(filled, bundle, Actionable.MODULATE);
        inventory.insert(loose, 1, Actionable.MODULATE);
        AEKey packed = new TestKey("packed");
        for (long needed : new long[] {1, 2}) {
            var pack = new FakePattern(packed, new IPatternDetails.IInput[] {
                    new FakeInput(1, new GenericStack(target, 1)), new FakeInput(1, new GenericStack(empty, needed))});
            var attempt = FastCraftingPlanner.tryAttempt(
                    service(Map.of(target, List.of(returning), packed, List.of(pack)), Set.of()),
                    new ChildCraftingSimulationState(inventory), null, packed, 1, true);
            assertTrue(attempt.handled());
            assertNotNull(attempt.plan());
            assertEquals(needed == 2, attempt.plan().simulation());
            if (needed == 1) {
                assertEquals(bundle, attempt.plan().usedItems().get(filled));
                assertEquals(1L, attempt.plan().usedItems().get(loose));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 3})
    void commonRemainderMixSharesStockWithExactInputAndReturnsOncePerTemplate(long bundle) {
        AEKey red = new TestKey("red-filled");
        AEKey blue = new TestKey("blue-filled");
        AEKey empty = new TestKey("empty");
        AEKey mixture = new TestKey("mixture");
        AEKey target = new TestKey("packaged");
        var mix = new FakePattern(mixture, new IPatternDetails.IInput[] {
                new FakeInput(empty, 200, new GenericStack(red, bundle), new GenericStack(blue, bundle)),
                new FakeInput(1, new GenericStack(red, 1))});
        var inventory = new ListCraftingInventory(key -> {});
        inventory.insert(red, 100 * bundle + 1, Actionable.MODULATE);
        inventory.insert(blue, 100 * bundle, Actionable.MODULATE);

        var reservedFirst = new FakePattern(mixture, new IPatternDetails.IInput[] {
                mix.getInputs()[1], mix.getInputs()[0]});
        var containers = new KeyCounter();
        var extracted = CraftingCpuHelper.extractPatternInputs(reservedFirst,
                new ChildCraftingSimulationState(inventory), null, new KeyCounter(), containers);
        assertNotNull(extracted);
        assertEquals(100 * bundle, extracted[1].get(red));
        assertEquals(100 * bundle, extracted[1].get(blue));
        assertEquals(200, containers.get(empty));

        for (long extra : new long[] {0, 1}) {
            var pack = new FakePattern(target, new IPatternDetails.IInput[] {
                    new FakeInput(1, new GenericStack(mixture, 1)),
                    new FakeInput(1, new GenericStack(empty, containers.get(empty) + extra))});
            var service = service(Map.of(target, List.of(pack), mixture, List.of(mix)), Set.of());
            var attempt = FastCraftingPlanner.tryAttempt(service, new ChildCraftingSimulationState(inventory),
                    null, target, 1, extra > 0);
            assertTrue(attempt.handled());
            var plan = attempt.plan();
            assertNotNull(plan);
            assertEquals(extra > 0, plan.simulation());
            assertEquals(extra, plan.missingItems().get(empty));
            assertEquals(extra, plan.missingItems().size());
            assertEquals(100 * bundle + 1, plan.usedItems().get(red));
            assertEquals(100 * bundle, plan.usedItems().get(blue));
            assertEquals(2, plan.usedItems().size());
            assertEquals(Map.of(mix, 1L, pack, 1L), plan.patternTimes());
        }
    }

    @Test
    void containerGroupsKeepBundlesWholeAndSeparateFromSingleUnits() {
        AEKey red = new TestKey("red");
        AEKey blue = new TestKey("blue");
        AEKey empty = new TestKey("empty");
        AEKey target = new TestKey("mixed-bundles");
        var pattern = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(empty, 2, new GenericStack(red, 1), new GenericStack(blue, 1)),
                new FakeInput(empty, 2, new GenericStack(red, 4), new GenericStack(blue, 4))});
        var inventory = new ListCraftingInventory(key -> {});
        inventory.insert(red, 6, Actionable.MODULATE);
        inventory.insert(blue, 4, Actionable.MODULATE);
        var service = service(Map.of(target, List.of(pattern)), Set.of());
        var feasible = FastCraftingPlanner.tryAttempt(service, new ChildCraftingSimulationState(inventory),
                null, target, 1, false);
        assertNotNull(feasible.plan());
        assertEquals(6L, feasible.plan().usedItems().get(red));
        assertEquals(4L, feasible.plan().usedItems().get(blue));

        inventory.insert(red, 1, Actionable.MODULATE);
        inventory.extract(blue, 1, Actionable.MODULATE);
        var shortage = FastCraftingPlanner.tryAttempt(service, new ChildCraftingSimulationState(inventory),
                null, target, 1, true);
        assertTrue(shortage.plan().simulation());
        assertFalse(shortage.plan().missingItems().isEmpty());
    }

    @Test
    void rejectedTemplateCannotFundThePlanOrPadItsStock() {
        AEKey rejected = new TestKey("sample");
        AEKey accepted = new TestKey("ingredient");
        AEKey raw = new TestKey("raw");
        AEKey target = new TestKey("result");
        var slot = new IPatternDetails.IInput() {
            @Override public GenericStack[] getPossibleInputs() {
                return new GenericStack[] {new GenericStack(rejected, 1), new GenericStack(accepted, 1)};
            }
            @Override public long getMultiplier() { return 1; }
            @Override public boolean isValid(AEKey key, Level level) { return accepted.equals(key); }
            @Override public AEKey getRemainingKey(AEKey key) { return null; }
        };
        var produce = new FakePattern(accepted, new IPatternDetails.IInput[] {new FakeInput(1, new GenericStack(raw, 1))});
        var assemble = new FakePattern(target, new IPatternDetails.IInput[] {slot});
        var service = service(Map.of(target, List.of(assemble), accepted, List.of(produce)), Set.of());
        var inventory = new ListCraftingInventory(key -> {});
        inventory.insert(rejected, 1, Actionable.MODULATE);
        var missing = FastCraftingPlanner.tryAttempt(service, new ChildCraftingSimulationState(inventory),
                null, target, 1, true);
        assertTrue(missing.plan().simulation());
        assertEquals(1, missing.plan().missingItems().get(raw));
        inventory.insert(raw, 1, Actionable.MODULATE);
        var ready = FastCraftingPlanner.tryAttempt(service, new ChildCraftingSimulationState(inventory),
                null, target, 1, false);
        assertNotNull(ready.plan());
        assertEquals(0, ready.plan().usedItems().get(rejected));
        assertEquals(1, ready.plan().usedItems().get(raw));
    }

    @Test
    void simultaneousSlotsReserveTheirInputsBeforeAnyReturn() {
        AEKey tool = new TestKey("tool");
        AEKey product = new TestKey("product");
        var catalyst = new FakeInput(tool, 1, new GenericStack(tool, 1));
        var consume = new FakeInput(1, new GenericStack(tool, 1));
        var consumePair = new FakeInput(tool, 1, new GenericStack(tool, 2));
        for (var slots : List.of(new FakeInput[]{catalyst, catalyst}, new FakeInput[]{catalyst, consume},
                new FakeInput[]{consume, catalyst}, new FakeInput[]{consumePair})) {
            var pattern = new FakePattern(product, slots);
            var service = service(Map.of(product, List.of(pattern)), Set.of());
            for (int count = 1; count <= 4; count++) {
                var inventory = new ListCraftingInventory(key -> {});
                inventory.insert(tool, count, Actionable.MODULATE);
                var attempt = FastCraftingPlanner.tryAttempt(service, new ChildCraftingSimulationState(inventory),
                        null, product, 3, true);
                int required = slots.length == 2 && slots[0] == catalyst && slots[1] == catalyst ? 2 : 4;
                assertEquals(count < required, attempt.plan().simulation());
                if (count >= required) assertEquals(required, attempt.plan().usedItems().get(tool));
            }
        }
    }

    @Test
    void partiallyFilledFirstBatchCanBootstrapLaterRefills() {
        AEKey red = new TestKey("refill-red");
        AEKey blue = new TestKey("refill-blue");
        AEKey empty = new TestKey("refill-empty");
        AEKey target = new TestKey("refill-target");
        var mix = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(empty, 2, new GenericStack(red, 1), new GenericStack(blue, 1))});
        var refill = new FakePattern(red, new IPatternDetails.IInput[] {new FakeInput(1, new GenericStack(empty, 1))});
        var service = service(Map.of(target, List.of(mix), red, List.of(refill)), Set.of());
        var inventory = new ListCraftingInventory(key -> {});
        inventory.insert(blue, 1, Actionable.MODULATE);
        inventory.insert(empty, 1, Actionable.MODULATE);
        var result = FastCraftingPlanner.tryAttempt(service, new ChildCraftingSimulationState(inventory),
                null, target, 2, false);
        assertNotNull(result.plan());
        assertEquals(1, result.plan().usedItems().get(blue));
        assertEquals(1, result.plan().usedItems().get(empty));
        assertEquals(Map.of(mix, 2L, refill, 3L), result.plan().patternTimes());
    }

    @Test
    void commonContainerReturnCannotRefillItsOwnFirstBatch() {
        AEKey red = new TestKey("refillable");
        AEKey blue = new TestKey("alternative");
        AEKey empty = new TestKey("empty");
        AEKey target = new TestKey("drink");
        var drink = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(empty, 2, new GenericStack(red, 1), new GenericStack(blue, 1))});
        var refill = new FakePattern(red, new IPatternDetails.IInput[] {new FakeInput(1, new GenericStack(empty, 1))});
        var service = service(Map.of(target, List.of(drink), red, List.of(refill)), Set.of());
        for (long seed : new long[] {0, 1, 2}) {
            var inventory = new ListCraftingInventory(key -> {});
            if (seed > 0) inventory.insert(empty, seed, Actionable.MODULATE);
            var attempt = FastCraftingPlanner.tryAttempt(service, new ChildCraftingSimulationState(inventory),
                    null, target, 3, true);
            assertEquals(seed < 2, attempt.plan().simulation(), "seed=" + seed);
            if (seed == 2) {
                assertEquals(2L, attempt.plan().usedItems().get(empty));
                assertEquals(Map.of(drink, 3L, refill, 6L), attempt.plan().patternTimes());
            }
        }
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

    private record FakeInput(AEKey remainder, long multiplier, GenericStack... possible) implements IPatternDetails.IInput {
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
