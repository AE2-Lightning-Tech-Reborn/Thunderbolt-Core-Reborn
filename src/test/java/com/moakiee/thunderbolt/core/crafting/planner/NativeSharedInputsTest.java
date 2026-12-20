package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.FastPlannerFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.Set;

import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.CalculationStrategy;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.CraftingPlan;
import appeng.crafting.execution.CraftingCpuHelper;
import appeng.crafting.inv.ListCraftingInventory;

import com.moakiee.thunderbolt.api.crafting.PlanningRequest;
import com.moakiee.thunderbolt.mixin.ae2.crafting.CraftingCalculationProbe;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Neither raw branch depends on the other, so the job must survive either execution order. */
class NativeSharedInputsTest {
    private final AEKey p = new TestKey("p"), f = new TestKey("f"), z = new TestKey("z");
    private final AEKey a = new TestKey("a"), b = new TestKey("b"), t = new TestKey("t");
    private final FakePattern first = branch(a, f), second = branch(b, z);
    private final FakePattern finish = new FakePattern(t, new FakeInput[]{
            new FakeInput(1, new GenericStack(a, 1)), new FakeInput(1, new GenericStack(b, 1))});
    private final Map<AEKey, List<IPatternDetails>> catalog =
            Map.of(a, List.of(first), b, List.of(second), t, List.of(finish));

    private FakePattern branch(AEKey out, AEKey other) {
        return new FakePattern(out, new FakeInput[]{
                new FakeInput(1, new GenericStack(p, 1), new GenericStack(other, 1))});
    }

    private KeyCounter stock(long common, long left, long right) {
        var stock = new KeyCounter();
        stock.add(p, common);
        stock.add(f, left);
        stock.add(z, right);
        return stock;
    }

    @ParameterizedTest
    @CsvSource({"1,1,1,1,1", "2,2,2,0,1", "2,3,1,1,2", "33,33,33,16,24", "33,66,33,0,33"})
    void nativeQuantitySurvivesBothTaskPriorities(int requested, int common, int left, int right, int maximum)
            throws Exception {
        var available = stock(common, left, right);
        var order = new PlanningRequest(null, service(catalog, Set.of()), network(available), t, requested,
                CalculationStrategy.CRAFT_LESS, null);
        var context = new AttemptContext();
        try (var ignored = PlanningCancellation.bind(context)) {
            var plan = CraftingCalculationProbe.candidate(order,
                    new FastPlannerEngineSession(order, FastCraftingPlanner.CalculationSession.v3(true)), context);
            assertFalse(plan.simulation());
            assertEquals(maximum, plan.finalOutput().amount());
            assertFalse(PlanningMetadataStore.blocksNative(plan));
            assertEquals(Map.of(first, (long) maximum, second, (long) maximum, finish, (long) maximum),
                    plan.patternTimes());
            for (var key : List.of(p, f, z)) assertTrue(plan.usedItems().get(key) <= available.get(key));
            if (requested == 1) {
                assertEquals(0, plan.usedItems().get(p));
                assertEquals(1, plan.usedItems().get(f));
                assertEquals(1, plan.usedItems().get(z));
            }
            // Every physical input held by the CPU, including spare fallback stock, is charged.
            long reserved = plan.usedItems().get(p) + plan.usedItems().get(f) + plan.usedItems().get(z);
            assertEquals(5L * 8 + 6L * maximum + reserved, plan.bytes());
            for (var tasks : List.of(List.of(first, second, finish), List.of(second, first, finish))) {
                var cpu = new ListCraftingInventory(key -> {});
                cpu.list.addAll(plan.usedItems());
                for (var task : tasks) {
                    for (int i = 0; i < maximum; i++) {
                        var produced = new KeyCounter();
                        assertNotNull(CraftingCpuHelper.extractPatternInputs(task, cpu, null, produced, new KeyCounter()));
                        cpu.list.addAll(produced);
                    }
                }
                assertEquals(maximum, cpu.list.get(t));
                assertEquals(reserved - 2L * maximum, cpu.list.get(p) + cpu.list.get(f) + cpu.list.get(z));
            }
        }
        assertEquals(common, available.get(p));
        assertEquals(left, available.get(f));
        assertEquals(right, available.get(z));
    }

    @Test
    void hostOnlyWithdrawalIsBlockedOnLateNativeCpuAndCannotSpendReservedStock() {
        var available = stock(1, 1, 1);
        var host = FastCraftingPlanner.tryAttempt(service(catalog, Set.of()), network(available), null, t, 1, false,
                (key, amount) -> z.equals(key) ? 0 : amount, FastCraftingPlanner.CalculationSession.v3(false)).plan();
        assertNotNull(host);
        assertTrue(PlanningMetadataStore.blocksNative(host));
        assertEquals(0, host.usedItems().get(z));
        var nativeAttempt = FastCraftingPlanner.tryAttempt(service(catalog, Set.of()), network(available), null, t, 1,
                false, (key, amount) -> z.equals(key) ? 0 : amount, FastCraftingPlanner.CalculationSession.v3(true));
        assertNull(nativeAttempt.plan());
        assertEquals(1, available.get(z));
    }

    @Test
    void withholdingTheLastPairProtectsTheOtherTasksSingle() {
        var pair = new FakePattern(a, new FakeInput[]{
                new FakeInput(1, new GenericStack(p, 2), new GenericStack(f, 1))});
        var tasks = Map.<IPatternDetails, Long>of(pair, 2L, second, 1L);
        var raw = stock(4, 1, 0);
        var plan = new CraftingPlan(new GenericStack(t, 1), 0, false, true, raw,
                new KeyCounter(), new KeyCounter(), tasks);
        assertTrue(NativeSlotReplay.blocksNative(plan, null));
        var logical = new CraftPlan<AEKey>(true, true, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, false);
        assertEquals(Map.of(p, 3L, f, 1L), NativeSlotReplay.check(logical, plan, null, raw::get, true));
        assertEquals(3, raw.get(p));
        assertFalse(NativeSlotReplay.blocksNative(plan, null));
        for (var order : List.of(List.of(pair, pair, second), List.of(pair, second, pair), List.of(second, pair, pair))) {
            var cpu = new ListCraftingInventory(key -> {});
            cpu.list.addAll(raw);
            for (var task : order)
                assertNotNull(CraftingCpuHelper.extractPatternInputs(task, cpu, null, new KeyCounter(), new KeyCounter()));
            cpu.list.removeZeros();
            assertTrue(cpu.list.isEmpty());
        }
    }

    @ParameterizedTest
    @CsvSource({"1,2", "2,2", "3,1", "3,2"})
    void everySmallWithdrawalAgreesWithBothNativePrioritiesForMixedBundles(int firstBundle, int secondBundle) {
        for (boolean reverse : List.of(false, true)) {
            var common = new GenericStack(p, firstBundle);
            var extra = new GenericStack(f, 3);
            var x = new FakePattern(a, new FakeInput[]{reverse ? new FakeInput(2, extra, common)
                    : new FakeInput(2, common, extra)});
            var y = new FakePattern(b, new FakeInput[]{new FakeInput(1, new GenericStack(p, secondBundle), new GenericStack(z, 1))});
            var tasks = Map.<IPatternDetails, Long>of(x, 2L, y, 3L);
            var reachable = new boolean[15][13][4];
            var logical = new CraftPlan<AEKey>(true, true, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, false);
            for (int pi = 0; pi <= 14; pi++) for (int fi = 0; fi <= 12; fi++) for (int zi = 0; zi <= 3; zi++) {
                var raw = stock(pi, fi, zi);
                var plan = new CraftingPlan(new GenericStack(t, 1), 0, false, true, raw, new KeyCounter(),
                        new KeyCounter(), tasks);
                boolean stalled = false;
                for (var order : List.of(List.of(x, y), List.of(y, x))) {
                    var cpu = new ListCraftingInventory(key -> {});
                    cpu.list.addAll(raw);
                    for (var task : order) {
                        for (int j = 0; j < tasks.get(task); j++)
                            stalled |= CraftingCpuHelper.extractPatternInputs(task, cpu, null,
                                    new KeyCounter(), new KeyCounter()) == null;
                    }
                }
                assertEquals(stalled, NativeSlotReplay.blocksNative(plan, null));
                // The prefix table enumerates all smaller withdrawals from the same warehouse.
                boolean possible = !stalled || pi > 0 && reachable[pi - 1][fi][zi]
                        || fi > 0 && reachable[pi][fi - 1][zi] || zi > 0 && reachable[pi][fi][zi - 1];
                reachable[pi][fi][zi] = possible;
                var repaired = NativeSlotReplay.check(logical, plan, null, raw::get, true);
                assertEquals(possible, repaired != null);
                if (possible) {
                    assertFalse(NativeSlotReplay.blocksNative(plan, null));
                    assertTrue(raw.get(p) <= pi && raw.get(f) <= fi && raw.get(z) <= zi);
                }
            }
        }
    }
}
