package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;

import com.moakiee.thunderbolt.core.crafting.planner.feedback.UnorderedByproductSafety;
import com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockSource;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;
import org.junit.jupiter.api.Test;

class ConservativeRingSearchTest {
    @Test void repeatsTheExactPrefixRequirementFromTheStockedState() {
        var summary = new ConservativeRingSearch.Round<>(product("p", "a", "b", "raw", 1, 1, 1),
                Map.of("raw", 3L, "a", 1L, "output", 2L), Map.of("raw", -2L, "output", 1L), 2);
        assertEquals(0, summary.requiredFor("raw", 0));
        assertEquals(3, summary.requiredFor("raw", 1));
        assertEquals(421, summary.requiredFor("raw", 210));
        assertEquals(1, summary.requiredFor("a", Long.MAX_VALUE));
        assertEquals(2, summary.requiredFor("output", Long.MAX_VALUE));
        assertThrows(ArithmeticException.class, () -> summary.requiredFor("raw", Long.MAX_VALUE));

        var assembly = assembly("p");
        var make = product("p", "a", "b", "raw", 1, 1, 1);
        var restore = transfer("b", "a", 1, 1);
        var builder = CraftGraph.<String>builder().pattern(assembly).pattern(make).pattern(restore);
        var shortRaw = builder.stock("raw", 2).build();
        assertNull(solve(shortRaw.withAdditionalStock(Map.of("raw", 1L)), 3, work -> true));
        var seeded = builder.stock("b", 1).build();
        assertNull(solve(seeded, 3, work -> true));
        var plan = solve(seeded.withAdditionalStock(Map.of("raw", 1L)), 3, work -> true);
        assertNotNull(plan);
        assertEquals(Map.of("b", 1L, "raw", 3L), plan.usedStock());
        assertEquals(Map.of(assembly, 3L, make, 3L, restore, 3L), plan.firings());
        assertTrue(UnorderedByproductSafety.allOrdersFinishSmall(plan, "target", 3));
    }

    @Test void combinesThirtyBatchesOfSevenWithOneSingleUnitBatch() {
        var assembly = assembly("p");
        var one = product("p", "a", "b", "raw", 1, 1, 2);
        var seven = product("p", "a", "b", "raw", 7, 7, 8);
        var restore = transfer("b", "a", 1, 1);
        var graph = CraftGraph.<String>builder().pattern(assembly).pattern(one).pattern(seven).pattern(restore)
                .stock("a", 1).stock("raw", 211).build();
        var plan = CraftPlannerV2.plan(graph, "target", 211);
        assertTrue(plan.feasible(), plan::toString);
        assertEquals(Map.of(one, 1L, seven, 30L, restore, 30L, assembly, 211L), plan.firings());
        assertEquals(Map.of("a", 1L, "raw", 211L), plan.usedStock());
        assertEquals(BigInteger.valueOf(483), plan.executionCount());
        assertFalse(plan.budgetExhausted());
        assertNull(solve(graph, 211, work -> false));
    }

    @Test void backtracksAcrossRingsCompetingForRawStock() {
        var aX = product("p", "a0", "a1", "x", 1, 1, 1);
        var aY = product("p", "a0", "a1", "y", 1, 1, 2);
        var bX = product("q", "b0", "b1", "x", 1, 1, 1);
        var bZ = product("q", "b0", "b1", "z", 1, 1, 2);
        var builder = CraftGraph.<String>builder().pattern(assembly("p", "q"))
                .pattern(aX).pattern(aY).pattern(bX).pattern(bZ)
                .pattern(transfer("a1", "a0", 1, 1)).pattern(transfer("b1", "b0", 1, 1))
                .stock("a0", 1).stock("b0", 1).stock("x", 2).stock("y", 1);
        assertNull(solve(builder.build(), 2, work -> true));
        var plan = solve(builder.stock("y", 1).build(), 2, work -> true);
        assertNotNull(plan);
        assertEquals(2L, plan.firings().get(aY));
        assertEquals(2L, plan.firings().get(bX));
        assertFalse(plan.firings().containsKey(aX));
        assertEquals(Map.of("x", 2L, "y", 2L, "a0", 1L, "b0", 1L), plan.usedStock());
        assertTrue(UnorderedByproductSafety.allOrdersFinishSmall(plan, "target", 2));
    }

    @Test void rejectsNonConservationGainDurabilityAndPrivateStockBeforeEnteringSearch() {
        var assembly = assembly("p");
        var unit = product("p", "a", "b", "raw", 1, 1, 1);
        var gain = product("p", "a", "b", "raw", 1, 2, 1);
        var restore = transfer("b", "a", 1, 1);
        var durable = stateful(CraftInput.finiteUse("tool", 1, 4));
        var privateStock = stateful(CraftInput.returnedFrom("tool", 1, new ReusableStockSource("host", "pool")));
        var tested = new AtomicInteger();
        for (var crafted : List.of(unit, gain, durable, privateStock)) {
            var returned = crafted == unit ? transfer("b", "a", 1, 2) : restore;
            var graph = CraftGraph.<String>builder().pattern(assembly).pattern(crafted).pattern(returned)
                    .stock("a", 1).stock("raw", 3).build();
            assertNull(solve(graph, 3, work -> { tested.incrementAndGet(); return true; }));
        }
        assertEquals(0, tested.get());
    }

    @Test void rejectsOverlappingRingsAndAnAcyclicByproductGraph() {
        var builder = CraftGraph.<String>builder().pattern(assembly("p", "q"))
                .pattern(product("p", "a", "b", "raw", 1, 1, 1))
                .pattern(product("q", "a", "b", "raw", 1, 1, 1))
                .stock("a", 1).stock("raw", 4);
        var unclosed = builder.build();
        assertNull(solve(unclosed, 2, work -> fail("an acyclic graph entered ring search")));
        var overlapping = builder.pattern(transfer("b", "a", 1, 1)).build();
        assertNull(solve(overlapping, 2, work -> true));
        assertNull(solve(overlapping, 2, work -> false));
    }

    @Test void rejectsAVectorWithASequentialWitnessAndADeadlockingOrder() {
        var assembly = assembly("p", "q");
        var p = product("p", "a", "b", "raw", 1, 1, 1);
        var q = product("q", "a", "c", "raw", 1, 1, 1);
        var restore = transfer("b", "a", 1, 1);
        var finish = transfer("c", "d", 1, 1);
        var graph = CraftGraph.<String>builder().pattern(assembly).pattern(p).pattern(q)
                .pattern(restore).pattern(finish).stock("a", 1).stock("raw", 2).build();
        var counts = Map.of(p, 1L, restore, 1L, q, 1L, finish, 1L, assembly, 1L);
        var used = Map.of("a", 1L, "raw", 2L);
        // p, restore, q, finish, assembly succeeds. Starting with q strands p.
        var raw = new CraftPlan<>(true, true, counts, used, Map.of(), Map.of(), Map.of(), 0, false);
        assertFalse(UnorderedByproductSafety.allOrdersFinishSmall(raw, "target", 1));
        assertNull(UnorderedByproductSafety.protectTokenRings(graph, counts, used, assembly, 1));
    }

    @Test void bufferedStockPrefersCheaperMixedBatchesOverExcessSingleRoute() {
        var assembly = assembly("p");
        var one = product("p", "s0", "s1", "raw", 1, 1, 2);
        var seven = product("p", "s0", "s1", "raw", 7, 7, 8);
        var builder = CraftGraph.<String>builder().pattern(assembly)
                .pattern(one).pattern(seven)
                .pattern(productProjection(one)).pattern(productProjection(seven))
                .stock("s0", 2).stock("raw", 422);
        // 31 return steps -> roundCost(one)=33, roundCost(seven)=39; 30*39+33=1203 < 31*39=1209.
        // Add two sibling rings so active.size() > 64 (matching S2/S3 where DAG safety falls back to ring search).
        for (int s = 1; s < 32; s++) {
            String from = "s" + s;
            String to = s == 31 ? "s0" : "s" + (s + 1);
            builder.pattern(transfer(from, to, 1, 1));
        }
        var q = product("q", "q0", "q1", "rawQ", 1, 1, 1);
        var r = product("r", "r0", "r1", "rawR", 1, 1, 1);
        var multiRingBuilder = CraftGraph.<String>builder().pattern(assembly("p", "q", "r"))
                .pattern(one).pattern(seven)
                .pattern(productProjection(one)).pattern(productProjection(seven))
                .pattern(q).pattern(productProjection(q))
                .pattern(r).pattern(productProjection(r))
                .stock("s0", 2).stock("raw", 422)
                .stock("q0", 1).stock("rawQ", 300)
                .stock("r0", 1).stock("rawR", 300);
        for (int s = 1; s < 32; s++) {
            String from = "s" + s;
            String to = s == 31 ? "s0" : "s" + (s + 1);
            multiRingBuilder.pattern(transfer(from, to, 1, 1));
        }
        for (int s = 1; s < 20; s++) {
            multiRingBuilder.pattern(transfer("q" + s, s == 19 ? "q0" : "q" + (s + 1), 1, 1));
            multiRingBuilder.pattern(transfer("r" + s, s == 19 ? "r0" : "r" + (s + 1), 1, 1));
        }
        var graph = multiRingBuilder.build();
        var result = CraftPlannerV2.planDetailed(graph, "target", 211);
        var plan = result.plan();
        assertTrue(plan.feasible(), plan::toString);
        assertEquals(30L, plan.firings().get(seven));
        assertEquals(1L, plan.firings().get(one));
        assertEquals(1L, plan.usedStock().get("s0"));
        assertEquals(211L, plan.usedStock().get("raw"));
        assertTrue(result.diagnostics().consumptionOptimizationProbes() > 0);

        // Also verify best count below floor (65 steps: roundCost(ten)=100, roundCost(six)=66;
        // floor=1 costs 232, onlyFirst=2 costs 200, count=0 costs 198).
        var ten = product("p", "a0", "a1", "raw", 10, 10, 35);
        var six = product("p", "a0", "a1", "raw", 6, 6, 1);
        var belowFloorBuilder = CraftGraph.<String>builder()
                .pattern(assembly).pattern(ten).pattern(six)
                .pattern(productProjection(ten)).pattern(productProjection(six))
                .stock("a0", 1).stock("raw", 30);
        for (int s = 1; s < 66; s++) {
            belowFloorBuilder.pattern(transfer("a" + s, s == 65 ? "a0" : "a" + (s + 1), 1, 1));
        }
        var belowFloor = CraftPlannerV2.planDetailed(belowFloorBuilder.build(), "target", 18);
        assertTrue(belowFloor.plan().feasible());
        assertEquals(3L, belowFloor.plan().firings().get(six));
        assertFalse(belowFloor.plan().firings().containsKey(ten));
        assertEquals(BigInteger.valueOf(3L * 66 + 18 - 65), belowFloor.plan().executionCount());
        assertEquals(0, belowFloor.diagnostics().consumptionOptimizationProbes());
    }

    @Test void bufferedStockPrefersCheaperExcessWholeBatchOverExpensiveMixedBatches() {
        var one = product("p", "s0", "s1", "raw", 1, 1, 2);
        var seven = product("p", "s0", "s1", "raw", 7, 7, 8);
        var q = product("q", "q0", "q1", "rawQ", 1, 1, 1);
        var builder = CraftGraph.<String>builder().pattern(assembly("p", "q"))
                .pattern(one).pattern(seven)
                .pattern(productProjection(one)).pattern(productProjection(seven))
                .pattern(q).pattern(productProjection(q))
                .stock("s0", 2).stock("raw", 200)
                .stock("q0", 1).stock("rawQ", 200);
        // 15 return steps -> roundCost(one)=17, roundCost(seven)=23; 8*23=184 < 7*23+4*17=229.
        for (int s = 1; s < 16; s++) {
            builder.pattern(transfer("s" + s, s == 15 ? "s0" : "s" + (s + 1), 1, 1));
        }
        for (int s = 1; s < 52; s++) {
            builder.pattern(transfer("q" + s, s == 51 ? "q0" : "q" + (s + 1), 1, 1));
        }
        var graph = builder.build();
        var result = CraftPlannerV2.planDetailed(graph, "target", 53);
        var plan = result.plan();
        assertTrue(plan.feasible(), plan::toString);
        assertEquals(8L, plan.firings().get(seven));
        assertFalse(plan.firings().containsKey(one));
        assertEquals(1L, plan.usedStock().get("s0"));
        assertEquals(56L, plan.usedStock().get("raw"));
        assertTrue(result.diagnostics().consumptionOptimizationProbes() > 0);
    }

    @Test void singleRingCertificateIncludesTheOpenTail() {
        var assemble = assembly("p");
        var one = product("p", "a", "b", "raw", 1, 1, 1);
        var two = product("p", "a", "b", "raw", 2, 2, 13);
        var restore = CraftPattern.weighted("a", 1, List.of(CraftInput.of("b", 1)), List.of(), new Object(), 10);
        var graph = CraftGraph.<String>builder().pattern(assemble).pattern(one).pattern(two).pattern(restore)
                .stock("a", 1).stock("raw", 2).build();

        var used = Map.of("a", 1L, "raw", 2L);
        var closed = UnorderedByproductSafety.protectTokenRings(
                graph, Map.of(one, 2L, restore, 2L, assemble, 2L), used, assemble, 2);
        assertNotNull(closed);
        assertEquals(BigInteger.valueOf(24), closed.executionCount());
        var witness = new RingWitness(used);
        witness.fire(one, 1);
        witness.fire(restore, 1);
        witness.fire(one, 1);
        witness.fire(assemble, 2);
        witness.check(2, 14);
        var tail = solveWithCertificate(graph, 2);
        assertNotNull(tail);
        assertTrue(tail.optimal());
        assertEquals(Map.of(one, 2L, restore, 1L, assemble, 2L), tail.plan().firings());
        assertEquals(BigInteger.valueOf(14), tail.plan().executionCount());
        assertTrue(UnorderedByproductSafety.allOrdersFinishSmall(tail.plan(), "target", 2));
        assertEquals(BigInteger.valueOf(14), CraftPlannerV2.plan(graph, "target", 2).executionCount());
    }

    @Test void publicPlanningCertifiesTheCheaperTailForTwoLongRings() {
        var assemble = assembly("p0", "p1");
        var builder = CraftGraph.<String>builder().pattern(assemble);
        var first = addLongRing(builder, 0, 1, 300, 1, true, false);
        var second = addLongRing(builder, 1, 1, 300, 1, false, false);
        var graph = builder.build();

        var tail = solveWithCertificate(graph, 17);
        assertNotNull(tail);
        assertTrue(tail.optimal());
        assertEquals(BigInteger.valueOf(616), tail.plan().executionCount());
        var witness = new RingWitness(tail.plan().usedStock());
        witness.produce(first.seven(), first.returns(), 3, false);
        witness.produce(second.one(), second.returns(), 17, false);
        witness.fire(assemble, 17);
        witness.check(17, 616);
        var result = CraftPlannerV2.planDetailed(graph, "target", 17);
        assertTrue(result.plan().feasible());
        assertEquals(BigInteger.valueOf(616), result.plan().executionCount());
        assertEquals(0, result.diagnostics().consumptionOptimizationProbes());
    }

    @Test void frozenThirtyTwoRingShapeSavesOneReturnWithEitherInventory() {
        for (int stockMultiplier : List.of(1, 2)) {
            var components = new String[32];
            var builder = CraftGraph.<String>builder();
            var rings = new ArrayList<RingFixture>();
            for (int i = 0; i < components.length; i++) {
                components[i] = "p" + i;
                rings.add(addLongRing(builder, i, stockMultiplier, 211 * stockMultiplier, 2, true, true));
            }
            var assemble = assembly(components);
            var graph = builder.pattern(assemble).build();
            var tail = solveWithCertificate(graph, 211);
            assertNotNull(tail);
            assertEquals(stockMultiplier == 1, tail.optimal());
            assertEquals(BigInteger.valueOf(37_715), tail.plan().executionCount());
            var witness = new RingWitness(tail.plan().usedStock());
            for (var ring : rings) {
                witness.produce(ring.seven(), ring.returns(), 30, true);
                witness.fire(ring.one(), 1);
            }
            witness.fire(assemble, 211);
            witness.check(211, 37_715);
        }
    }

    @Test void oneRoundTailAndInvalidDispatchVectorsAreCheckedIndependently() {
        var assemble = assembly("p");
        var make = product("p", "a", "b", "raw", 1, 1, 1);
        var restore = transfer("b", "a", 1, 1);
        var graph = CraftGraph.<String>builder().pattern(assemble).pattern(make).pattern(restore)
                .stock("a", 1).stock("raw", 2).build();
        var used = Map.of("a", 1L, "raw", 1L);
        var counts = Map.of(assemble, 1L, make, 1L);
        assertNull(UnorderedByproductSafety.protectTokenRings(graph, counts, used, assemble, 1));
        var tail = UnorderedByproductSafety.protectTokenRingTails(graph, counts, used, assemble, 1, Set.of("a", "b"));
        assertNotNull(tail);
        assertTrue(UnorderedByproductSafety.allOrdersFinishSmall(tail, "target", 1));
        assertEquals(counts, solveWithCertificate(graph, 1).plan().firings());
        assertNull(UnorderedByproductSafety.protectTokenRingTails(
                graph, Map.of(assemble, 2L, make, 2L), Map.of("a", 1L, "raw", 2L),
                assemble, 2, Set.of("a", "b")));
        assertNull(UnorderedByproductSafety.protectTokenRingTails(
                graph, Map.of(assemble, 1L, make, 1L, restore, 1L), Map.of("raw", 1L),
                assemble, 1, Set.of("a", "b")));
    }

    @Test void externalByproductProducerLeavesTailOptimalityUnknown() {
        var assemble = assembly("p");
        var make = product("p", "a", "b", "raw", 1, 1, 1);
        var restore = transfer("b", "a", 1, 1);
        var sideProducer = new CraftPattern<>("other", 1, List.of(CraftInput.of("stock", 1)),
                List.of(CraftOutput.of("p", 2)), new Object());
        var graph = CraftGraph.<String>builder().pattern(assemble).pattern(make).pattern(restore).pattern(sideProducer)
                .stock("a", 1).stock("raw", 2).stock("stock", 1).build();
        var result = solveWithCertificate(graph, 2);
        assertNotNull(result);
        assertFalse(result.optimal());
    }

    private record RingFixture(CraftPattern<String> one, CraftPattern<String> seven,
            List<CraftPattern<String>> returns) {}

    private static RingFixture addLongRing(CraftGraph.Builder<String> builder, int ring, int tokens, int rawStock,
            int singleCost, boolean largeBatch, boolean reverse) {
        String prefix = "ring" + ring + "/";
        String component = "p" + ring;
        String raw = "raw" + ring;
        var one = product(component, prefix + "0", prefix + "1", raw, 1, 1, singleCost);
        builder.pattern(one).pattern(productProjection(one)).stock(prefix + "0", tokens).stock(raw, rawStock);
        CraftPattern<String> seven = null;
        if (largeBatch) {
            seven = product(component, prefix + "0", prefix + "1", raw, 7, 7, 8);
            builder.pattern(seven).pattern(productProjection(seven));
        }
        var returns = new ArrayList<CraftPattern<String>>();
        for (int state = 1; state < 32; state++) {
            String from = prefix + state;
            String to = prefix + ((state + 1) % 32);
            var step = transfer(from, to, 1, 1);
            returns.add(step);
            builder.pattern(step);
            if (reverse)
                builder.pattern(CraftPattern.weighted(from, 1, List.of(CraftInput.of(to, 1)), List.of(), new Object(), 3));
        }
        return new RingFixture(one, seven, returns);
    }

    private static final class RingWitness {
        private final Map<String, Long> stock;
        private long cost;

        RingWitness(Map<String, Long> usedStock) {
            stock = new HashMap<>(usedStock);
        }

        void produce(CraftPattern<String> product, List<CraftPattern<String>> returns,
                int rounds, boolean lastReturn) {
            for (int i = 0; i < rounds; i++) {
                fire(product, 1);
                if (lastReturn || i + 1 < rounds)
                    for (var step : returns) fire(step, 1);
            }
        }

        void fire(CraftPattern<String> route, long count) {
            for (var input : route.inputs()) {
                long remaining = stock.merge(input.key(), -input.amount() * count, Long::sum);
                assertTrue(remaining >= 0, input.key());
            }
            stock.merge(route.output(), route.outputAmount() * count, Long::sum);
            for (var output : route.byproducts()) stock.merge(output.key(), output.amount() * count, Long::sum);
            cost += route.executionCost() * count;
        }

        void check(long amount, long expectedCost) {
            assertEquals(amount, stock.getOrDefault("target", 0L));
            assertEquals(expectedCost, cost);
        }
    }

    @Test void certificateReturnsFalseWhenSuboptimalOrBypassExists() {
        // 1. Shared raw stock contention forces ring p off its independent minimum cost.
        var pCheap = product("p", "a0", "a1", "shared", 1, 1, 1);
        var pCostly = product("p", "a0", "a1", "alt", 1, 1, 5);
        var qOnly = product("q", "b0", "b1", "shared", 1, 1, 1);
        var contendedGraph = CraftGraph.<String>builder().pattern(assembly("p", "q"))
                .pattern(pCheap).pattern(pCostly).pattern(qOnly)
                .pattern(transfer("a1", "a0", 1, 1)).pattern(transfer("b1", "b0", 1, 1))
                .stock("a0", 1).stock("b0", 1).stock("shared", 2).stock("alt", 2).build();
        var contendedCert = solveWithCertificate(contendedGraph, 2);
        assertNotNull(contendedCert);
        assertFalse(contendedCert.optimal());
        var contendedDetailed = CraftPlannerV2.planDetailed(contendedGraph, "target", 2);
        assertTrue(contendedDetailed.plan().feasible());
        assertTrue(contendedDetailed.diagnostics().consumptionOptimizationProbes() > 0);

        // 2. Equal execution cost but lower raw consumption exists when shared stock forces higher raw.
        var pHeavyRaw = product("p", "a0", "a1", "heavy", 5, 1, 1);
        var pLightRaw = product("p", "a0", "a1", "shared", 1, 1, 1);
        var sameCostLowerRawGraph = CraftGraph.<String>builder().pattern(assembly("p", "q"))
                .pattern(pHeavyRaw).pattern(pLightRaw).pattern(qOnly)
                .pattern(transfer("a1", "a0", 1, 1)).pattern(transfer("b1", "b0", 1, 1))
                .stock("a0", 1).stock("b0", 1).stock("shared", 2).stock("heavy", 10).build();
        var sameCostCert = solveWithCertificate(sameCostLowerRawGraph, 2);
        assertNotNull(sameCostCert);
        assertFalse(sameCostCert.optimal());
        var sameCostDetailed = CraftPlannerV2.planDetailed(sameCostLowerRawGraph, "target", 2);
        assertTrue(sameCostDetailed.plan().feasible());
        assertTrue(sameCostDetailed.diagnostics().consumptionOptimizationProbes() > 0);

        // 3. Stocked target surplus / extra stocked component producer / tag bypass cannot skip optimization.
        var unit = product("p", "a", "b", "raw", 1, 1, 1);
        var surplusTargetGraph = CraftGraph.<String>builder()
                .pattern(new CraftPattern<>("target", 5, List.of(CraftInput.of("p", 1)), new Object()))
                .pattern(unit).pattern(transfer("b", "a", 1, 1))
                .stock("target", 1).stock("a", 1).stock("raw", 2).build();
        var surplusCert = solveWithCertificate(surplusTargetGraph, 4);
        assertNotNull(surplusCert);
        assertFalse(surplusCert.optimal());

        // 4. Tag conversion bypass on stocked sibling component: must return false and optimizer improves it.
        var pBypass = product("p", "a", "b", "rawP", 1, 1, 1);
        var bypassGraph = CraftGraph.<String>builder()
                .pattern(assembly("p", "q"))
                .pattern(pBypass).pattern(productProjection(pBypass))
                .pattern(transfer("b", "a", 1, 1))
                .pattern(CraftPattern.tagConversion("altQ", "q", new Object()))
                .pattern(transfer("altQ2", "q", 1, 1))
                .stock("a", 1).stock("rawP", 2).stock("q", 2).build();
        var bypassCert = solveWithCertificate(bypassGraph, 2);
        assertNotNull(bypassCert);
        assertFalse(bypassCert.optimal());
        var bypassDetailed = CraftPlannerV2.planDetailed(bypassGraph, "target", 2);
        assertTrue(bypassDetailed.plan().feasible());
        assertTrue(bypassDetailed.diagnostics().consumptionOptimizationProbes() > 0);

        // A one-token tail is feasible even when the extra starting token leaves its lower bound unknown.
        var ringOnly = product("p", "a", "b", "raw", 2, 2, 1);
        var ringAlt = product("p", "a", "b", "rawAlt", 2, 2, 5);
        var costlyReturn = CraftPattern.weighted("a", 1, List.of(CraftInput.of("b", 1)),
                List.of(), new Object(), 10);
        var directNoReturnGraph = CraftGraph.<String>builder()
                .pattern(assembly("p"))
                .pattern(ringOnly).pattern(ringAlt).pattern(costlyReturn)
                .stock("a", 2).stock("raw", 2).stock("rawAlt", 2).build();
        var nonCyclicCert = solveWithCertificate(directNoReturnGraph, 2);
        assertNotNull(nonCyclicCert);
        assertFalse(nonCyclicCert.optimal());
        assertEquals(BigInteger.valueOf(3), nonCyclicCert.plan().executionCount());
        assertFalse(nonCyclicCert.plan().firings().containsKey(costlyReturn));
    }

    private static ConservativeRingSearch.SearchResult<String> solveWithCertificate(
            CraftGraph<String> graph, long amount) {
        var assembly = ConservativeRingSearch.candidateAssembly(graph, null, "target", amount);
        return assembly == null ? null
                : ConservativeRingSearch.tryPlanWithCertificate(graph, null, assembly, amount, work -> true);
    }

    private static CraftPlan<String> solve(CraftGraph<String> graph, long amount, IntPredicate work) {
        var assembly = ConservativeRingSearch.candidateAssembly(graph, null, "target", amount);
        return assembly == null ? null : ConservativeRingSearch.tryPlan(graph, null, assembly, amount, work);
    }

    private static CraftPattern<String> assembly(String... components) {
        var inputs = java.util.Arrays.stream(components).map(key -> CraftInput.of(key, 1)).toList();
        return new CraftPattern<>("target", 1, inputs, new Object());
    }

    private static CraftPattern<String> product(String component, String from, String to,
            String raw, long input, long output, int cost) {
        return CraftPattern.weighted(component, output, List.of(CraftInput.of(from, 1), CraftInput.of(raw, input)),
                List.of(CraftOutput.of(to, 1)), new Object(), cost);
    }

    private static CraftPattern<String> productProjection(CraftPattern<String> product) {
        var byproduct = product.byproducts().getFirst();
        return CraftPattern.weighted(byproduct.key(), byproduct.amount(), product.inputs(),
                List.of(CraftOutput.of(product.output(), product.outputAmount())),
                product.source(), product.executionCost());
    }

    private static CraftPattern<String> transfer(String from, String to, long input, long output) {
        return new CraftPattern<>(to, output, List.of(CraftInput.of(from, input)), new Object());
    }

    private static CraftPattern<String> stateful(CraftInput<String> tool) {
        return new CraftPattern<>("p", 1, List.of(CraftInput.of("a", 1), CraftInput.of("raw", 1), tool),
                List.of(CraftOutput.of("b", 1)), new Object());
    }
}
