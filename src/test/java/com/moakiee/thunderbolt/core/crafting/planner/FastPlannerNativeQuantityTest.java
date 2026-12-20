package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.AttemptContext;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.FakeInput;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.FakePattern;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.TestKey;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.network;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.service;
import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.storage;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.CalculationStrategy;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.execution.CraftingCpuHelper;
import appeng.crafting.inv.ListCraftingInventory;
import net.minecraft.world.level.Level;

import com.moakiee.thunderbolt.api.crafting.PlanningRequest;
import com.moakiee.thunderbolt.core.crafting.algorithm.PlanningCandidateDeclinedException;
import com.moakiee.thunderbolt.mixin.ae2.crafting.CraftingCalculationProbe;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Native AE2 resolves each slot in declared order after the entire job's raw stock has been withdrawn. */
class FastPlannerNativeQuantityTest {
    private final AEKey plain = new TestKey("plain");
    private final AEKey filled = new TestKey("filled");
    private final AEKey empty = new TestKey("empty");
    private final AEKey mid = new TestKey("mid");
    private final AEKey target = new TestKey("target");

    @ParameterizedTest
    @CsvSource({"false,18,7,6,7,80", "true,5,6,3,3,64"})
    void mixedContainerChargesFollowTheActualExtraction(boolean twoSlots, int p, int f,
            int required, int actual, int bytes) {
        var water = new GenericStack(filled, 1);
        var item = new GenericStack(plain, twoSlots ? 1 : 2);
        var flexible = new IPatternDetails.IInput() {
            @Override public GenericStack[] getPossibleInputs() {
                return twoSlots ? new GenericStack[]{water, item} : new GenericStack[]{item, water};
            }
            @Override public long getMultiplier() { return twoSlots ? 1 : 4; }
            @Override public boolean isValid(AEKey key, Level level) { return plain.equals(key) || filled.equals(key); }
            @Override public AEKey getRemainingKey(AEKey key) { return filled.equals(key) ? empty : null; }
        };
        var stage = new FakePattern(mid, twoSlots
                ? new IPatternDetails.IInput[]{flexible, new FakeInput(1, water, item)}
                : new IPatternDetails.IInput[]{flexible});
        var pack = new FakePattern(target, new IPatternDetails.IInput[]{
                new FakeInput(1, new GenericStack(mid, 4)), new FakeInput(1, new GenericStack(empty, required))});
        var catalog = service(Map.of(mid, List.of(stage), target, List.of(pack)), Set.of());
        var stock = new KeyCounter();
        stock.add(plain, p);
        stock.add(filled, f);
        var attempt = FastCraftingPlanner.tryAttempt(catalog, network(stock), null, target, 1, false,
                null, FastCraftingPlanner.CalculationSession.v3(true));
        var plan = attempt.plan();
        assertNotNull(plan);
        assertFalse(plan.simulation());
        assertEquals(Map.of(stage, 4L, pack, 1L), plan.patternTimes());
        var inventory = new ListCraftingInventory(key -> {});
        inventory.list.addAll(plan.usedItems());
        for (int i = 0; i < 4; i++) {
            var output = new KeyCounter();
            var returns = new KeyCounter();
            assertNotNull(CraftingCpuHelper.extractPatternInputs(stage, inventory, null, output, returns));
            inventory.list.addAll(output);
            inventory.list.addAll(returns);
        }
        assertEquals(actual, inventory.list.get(empty));
        assertNotNull(CraftingCpuHelper.extractPatternInputs(pack, inventory, null, new KeyCounter(), new KeyCounter()));
        assertEquals(actual - required, inventory.list.get(empty));
        assertEquals(p, stock.get(plain));
        assertEquals(f, stock.get(filled));
        // One slot: 36 units + 5 firings + 7 returns + 4 nodes. Two slots:
        // 16 units + 5 firings + 3 actual returns + 5 nodes.
        assertEquals(bytes, plan.bytes());
    }

    // Enumerate every pair of stock amounts the CPU could have received. Both slots try plain
    // first. If assembly requires a bucket, every copy must return one from the first slot.
    // No AE2 extraction helper or planner participates in this independent bound.
    private static int maximum(int request, int plainStock, int filledStock, int first, int second, boolean bucket) {
        int best = 0;
        for (int p = 0; p <= plainStock; p++) {
            for (int f = 0; f <= filledStock; f++) {
                int plain = p;
                int filled = f;
                for (int made = 0; made < request; made++) {
                    if (plain > 0) {
                        if (bucket) break;
                        plain--;
                    } else {
                        filled -= first;
                    }
                    if (plain > 0) plain--;
                    else filled -= second;
                    if (filled < 0) break;
                    best = Math.max(best, made + 1);
                }
            }
        }
        return best;
    }

    @ParameterizedTest
    @CsvSource({"2,1", "32,1", "33,1", "50,1", "2,2", "32,2", "33,2", "50,2"})
    void plainFirstCanOmitPlainToSupplyAllRequiredContainers(int request, int bundle) throws Exception {
        // One plain item in the CPU would take the first slot and lose an empty bucket.
        verify(request, 2, 2 * (request - 1) * bundle, bundle, bundle, true, request - 1);
    }

    @ParameterizedTest
    @CsvSource({"32,1,2,26", "33,1,2,27", "50,1,2,41", "32,2,1,32", "33,2,1,33", "50,2,1,50"})
    void unequalBundleSizesRespectTheNativeOrder(int request, int first, int second, int expected)
            throws Exception {
        verify(request, request, first * request, first, second, false, expected);
    }

    private void verify(int request, int plainStock, int filledStock, int first, int second,
            boolean bucket, int expected) throws Exception {
        assertEquals(expected, maximum(request, plainStock, filledStock, first, second, bucket));
        var p = new GenericStack(plain, 1);
        var one = new IPatternDetails.IInput() {
            @Override public GenericStack[] getPossibleInputs() {
                return new GenericStack[] {p, new GenericStack(filled, first)};
            }
            @Override public long getMultiplier() { return 1; }
            @Override public boolean isValid(AEKey key, Level level) { return plain.equals(key) || filled.equals(key); }
            @Override public AEKey getRemainingKey(AEKey key) { return bucket && filled.equals(key) ? empty : null; }
        };
        var two = new FakeInput(1, p, new GenericStack(filled, second));
        var stage = new FakePattern(bucket ? mid : target, new IPatternDetails.IInput[] {one, two});
        var pack = new FakePattern(target, new IPatternDetails.IInput[] {
                new FakeInput(1, new GenericStack(mid, 1)), new FakeInput(1, new GenericStack(empty, 1))});
        var catalog = service(bucket ? Map.of(mid, List.of(stage), target, List.of(pack))
                : Map.of(target, List.of(stage)), Set.of());
        var stock = new KeyCounter();
        stock.add(plain, plainStock);
        stock.add(filled, filledStock);
        stock.add(target, 50);
        var order = new PlanningRequest(null, catalog, network(stock), target, request,
                CalculationStrategy.CRAFT_LESS, null);
        var context = new AttemptContext();
        ICraftingPlan plan;
        try (var ignored = PlanningCancellation.bind(context)) {
            try {
                plan = CraftingCalculationProbe.candidate(order,
                        new FastPlannerEngineSession(order, FastCraftingPlanner.CalculationSession.v3()), context);
            } catch (InvocationTargetException failure) {
                if (!(failure.getCause() instanceof PlanningCandidateDeclinedException)) throw failure;
                plan = CraftingCalculationProbe.nativePlan(order, storage(stock));
            }
        }
        assertEquals(expected, plan.simulation() ? 0 : plan.finalOutput().amount());
        assertFalse(plan.simulation());
        assertTrue(plan.missingItems().isEmpty());
        assertTrue(plan.emittedItems().isEmpty());
        assertEquals(target, plan.finalOutput().what());
        assertEquals(bucket ? Map.of(stage, (long) expected, pack, (long) expected)
                : Map.of(stage, (long) expected), plan.patternTimes());
        for (var used : plan.usedItems()) {
            assertTrue(Set.of(plain, filled).contains(used.getKey()));
            assertTrue(used.getLongValue() > 0 && used.getLongValue() <= stock.get(used.getKey()));
        }
        assertEquals(plainStock, stock.get(plain));
        assertEquals(filledStock, stock.get(filled));
        assertEquals(50, stock.get(target));

        // Verify the independent optimum with AE2's actual extractor and the exposed original patterns.
        var cpu = new ListCraftingInventory(key -> {});
        cpu.list.addAll(plan.usedItems());
        for (var task : bucket ? List.of(stage, pack) : List.of(stage)) {
            for (int i = 0; i < expected; i++) {
                var output = new KeyCounter();
                var returned = new KeyCounter();
                assertNotNull(CraftingCpuHelper.extractPatternInputs(task, cpu, null, output, returned));
                cpu.list.addAll(output);
                cpu.list.addAll(returned);
            }
        }
        assertEquals(expected, cpu.list.get(target));
        assertEquals(0, cpu.list.get(plain));
        assertEquals(0, cpu.list.get(filled));
        assertEquals(0, cpu.list.get(mid));
        assertEquals(0, cpu.list.get(empty));
    }
}
