package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.*;
import org.junit.jupiter.api.Test;
import com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockSource;

class MaterialFootprintCanonicalizationTest {
    @Test
    void smallAndLargeRecipesMatchIndependentExactCanonicalShapes() throws Exception {
        Class<?> indexClass = MaterialFootprintIndex.class;
        Class<?> internerClass = Class.forName(indexClass.getName() + "$FootprintInterner");
        Class<?> termClass = Class.forName(indexClass.getName() + "$MaterialTerm");
        Class<?> recipeClass = Class.forName(indexClass.getName() + "$MaterialRecipe");
        var internerCtor = internerClass.getDeclaredConstructor(); internerCtor.setAccessible(true);
        var interner = internerCtor.newInstance();
        var lookupMethod = internerClass.getDeclaredMethod("lookup", Object.class); lookupMethod.setAccessible(true);
        var termCtor = termClass.getDeclaredConstructor(int.class, long.class); termCtor.setAccessible(true);
        var recipeCtor = recipeClass.getDeclaredConstructor(long.class, List.class); recipeCtor.setAccessible(true);
        var method = indexClass.getDeclaredMethod("materialFootprint", CraftPattern.class,
                Map.class, internerClass, int[].class, long[].class);
        method.setAccessible(true);
        var random = new Random(2026100123L);
        int[] scratchIds = new int[8]; long[] scratchAmounts = new long[8];
        long[] sizes = {1, 2, 9, Integer.MAX_VALUE, Long.MAX_VALUE / 2, Long.MAX_VALUE};
        for (int sample = 0; sample < 4_096; sample++) {
            var mapped = new HashMap<Integer, Integer>();
            for (int key = 0; key < 12; key++) if (random.nextInt(12) != 0) mapped.put(key, 1 + random.nextInt(7));
            var inputs = new ArrayList<CraftInput<Integer>>();
            for (int k = 0, count = sample % 17; k < count; k++) {
                int key = random.nextInt(12); long amount = sizes[random.nextInt(sizes.length)];
                inputs.add(switch (sample % 41) {
                    case 0 -> CraftInput.returned(key, amount);
                    case 1 -> CraftInput.consumedReturning(key, amount, 90);
                    case 2 -> CraftInput.returnedFrom(key, amount, new ReusableStockSource("host", "pool"));
                    default -> CraftInput.of(key, amount);
                });
            }
            var pattern = new CraftPattern<>(99, 1 + random.nextInt(7), inputs,
                    sample % 23 == 0 ? List.of(new CraftOutput<>(98, 1)) : List.of(), null);
            Object actual = method.invoke(null, pattern, mapped, interner, scratchIds, scratchAmounts);
            boolean admitted = pattern.byproducts().isEmpty();
            var sums = new TreeMap<Integer, BigInteger>();
            for (var input : inputs) {
                Integer id = mapped.get(input.key());
                if (input.returned() || input.remainder() != null || input.reusableStockSource() != null || id == null) {
                    admitted = false; continue;
                }
                var sum = sums.merge(id, BigInteger.valueOf(input.amount()), BigInteger::add);
                if (sum.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) admitted = false;
            }
            if (!admitted) {
                if (actual != null) throw new AssertionError("admission " + sample);
            } else {
                var terms = new ArrayList<Object>();
                for (var entry : sums.entrySet()) terms.add(termCtor.newInstance(entry.getKey(), entry.getValue().longValueExact()));
                Object shape = recipeCtor.newInstance(pattern.outputAmount(), List.copyOf(terms));
                if (actual == null || !actual.equals(lookupMethod.invoke(interner, shape))) {
                    throw new AssertionError("shape " + sample);
                }
            }
        }
    }

    @Test
    void narrowAndWideSingleInputPatternsUnifyToSameFootprintAndPlannerClassification() {
        // Two equivalent intermediates B1 and B2 each made from 1x RAW -> 1x Bi (no stock, no surplus).
        CraftPattern<String> makeB1 = new CraftPattern<>("B1", 1, List.of(CraftInput.of("RAW", 1)), List.of(), "makeB1");
        CraftPattern<String> makeB2 = new CraftPattern<>("B2", 1, List.of(CraftInput.of("RAW", 1)), List.of(), "makeB2");

        // Narrow single-slot: 10x B1 -> 1x T
        CraftPattern<String> narrowSingle = CraftPattern.weighted(
                "T", 1, List.of(CraftInput.of("B1", 10)), List.of(), "narrowSingle", 1);
        // Narrow duplicate-slot (<=8): 4x B1 + 6x B2 -> 1x T
        CraftPattern<String> narrowDup = CraftPattern.weighted(
                "T", 1, List.of(CraftInput.of("B1", 4), CraftInput.of("B2", 6)), List.of(), "narrowDup", 1);
        // Wide duplicate-slot (>8): 5x (1x B1) + 5x (1x B2) -> 1x T (10 raw slots collapsing to 1 scalar term)
        List<CraftInput<String>> wideInputs = new ArrayList<>();
        for (int i = 0; i < 5; i++) wideInputs.add(CraftInput.of("B1", 1));
        for (int i = 0; i < 5; i++) wideInputs.add(CraftInput.of("B2", 1));
        CraftPattern<String> wideDup = CraftPattern.weighted("T", 1, wideInputs, List.of(), "wideDup", 5);

        // Distinct amount (11 instead of 10) must NOT share the footprint.
        CraftPattern<String> differentAmount = CraftPattern.weighted(
                "T", 1, List.of(CraftInput.of("B1", 11)), List.of(), "differentAmount", 1);

        CraftGraph<String> graph = CraftGraph.<String>builder()
                .pattern(makeB1)
                .pattern(makeB2)
                .pattern(narrowSingle)
                .pattern(narrowDup)
                .pattern(wideDup)
                .pattern(differentAmount)
                .stock("RAW", 100L)
                .build();

        Map<String, List<CraftPattern<String>>> byOut = new LinkedHashMap<>();
        byOut.put("T", List.of(narrowSingle, narrowDup, wideDup, differentAmount));
        byOut.put("B1", List.of(makeB1));
        byOut.put("B2", List.of(makeB2));
        byOut.put("RAW", List.of());

        Map<CraftPattern<String>, Integer> fps = MaterialFootprintIndex.build(
                graph, List.of("T", "B1", "B2", "RAW"), byOut);
        Integer fpSingle = fps.get(narrowSingle);
        Integer fpDup = fps.get(narrowDup);
        Integer fpWide = fps.get(wideDup);
        Integer fpDiff = fps.get(differentAmount);
        assertNotNull(fpSingle);
        assertEquals(fpSingle, fpDup, "narrow duplicate-slot single input should match single-slot");
        assertEquals(fpSingle, fpWide, "wide (>8 slots) collapsed single input should match narrow single-slot");
        assertNotEquals(fpSingle, fpDiff, "different total input amount must keep distinct footprint");

        // End-to-end planner check: narrowSingle + wideDup are non-contended, picks cheapest route & preserves source.
        CraftGraph<String> plannerGraph = CraftGraph.<String>builder()
                .pattern(makeB1)
                .pattern(makeB2)
                .pattern(wideDup)
                .pattern(narrowSingle)
                .stock("RAW", 20L)
                .build();
        CraftPlan<String> plan = CraftPlannerV2.plan(plannerGraph, "T", 2L);
        assertTrue(plan.feasible());
        assertEquals(20L, plan.usedStock().getOrDefault("RAW", 0L));
        // Each T requires 10x B1 (10 crafts of makeB1, cost 10) + 1 craft of narrowSingle (cost 1) = 11 per T -> 22 total.
        // wideDup would cost 10 + 5 = 15 per T -> 30 total.
        assertEquals(java.math.BigInteger.valueOf(22L), plan.executionCount());
        assertEquals(2L, plan.firings().getOrDefault(narrowSingle, 0L));
        assertEquals(0L, plan.firings().getOrDefault(wideDup, 0L));
    }

    @Test
    void narrowAndWideOverflowSingleInputAggregationAreBothRejected() {
        long halfPlus = (Long.MAX_VALUE / 2L) + 1L;
        CraftPattern<String> narrowOverflow = new CraftPattern<>(
                "T", 1, List.of(CraftInput.of("RAW", halfPlus), CraftInput.of("RAW", halfPlus)), List.of(), "no");
        List<CraftInput<String>> wideSlots = new ArrayList<>();
        for (int i = 0; i < 9; i++) wideSlots.add(CraftInput.of("RAW", Long.MAX_VALUE / 4L));
        CraftPattern<String> wideOverflow = new CraftPattern<>("T", 1, wideSlots, List.of(), "wo");

        CraftGraph<String> graph = CraftGraph.<String>builder()
                .pattern(narrowOverflow)
                .pattern(wideOverflow)
                .build();
        Map<String, List<CraftPattern<String>>> byOut = Map.of(
                "T", List.of(narrowOverflow, wideOverflow),
                "RAW", List.of());
        Map<CraftPattern<String>, Integer> fps = MaterialFootprintIndex.build(graph, List.of("T", "RAW"), byOut);
        assertNull(fps.get(narrowOverflow), "narrow sum overflow must stay unclassified");
        assertNull(fps.get(wideOverflow), "wide sum overflow must stay unclassified");
    }

    @Test
    void singleInputTableHandlesRehashAndDistinctFieldCombinationsWithoutCollisionMixup() {
        List<CraftPattern<String>> patterns = new ArrayList<>();
        CraftGraph.Builder<String> builder = CraftGraph.builder();
        for (int outAmt = 1; outAmt <= 8; outAmt++) {
            for (int inAmt = 1; inAmt <= 32; inAmt++) {
                CraftPattern<String> p = new CraftPattern<>(
                        "T", outAmt, List.of(CraftInput.of("RAW", inAmt)), List.of(), "p-" + outAmt + "-" + inAmt);
                patterns.add(p);
                builder.pattern(p);
            }
        }
        // Add an exact duplicate of every entry to verify stable hit after rehashes.
        List<CraftPattern<String>> duplicates = new ArrayList<>();
        for (int outAmt = 1; outAmt <= 8; outAmt++) {
            for (int inAmt = 1; inAmt <= 32; inAmt++) {
                CraftPattern<String> p = new CraftPattern<>(
                        "T", outAmt, List.of(CraftInput.of("RAW", inAmt)), List.of(), "d-" + outAmt + "-" + inAmt);
                duplicates.add(p);
                builder.pattern(p);
            }
        }
        List<CraftPattern<String>> all = new ArrayList<>(patterns);
        all.addAll(duplicates);
        Map<CraftPattern<String>, Integer> fps = MaterialFootprintIndex.build(
                builder.build(), List.of("T", "RAW"), Map.of("T", all, "RAW", List.of()));
        Set<Integer> uniqueIds = new HashSet<>();
        for (int i = 0; i < patterns.size(); i++) {
            Integer id1 = fps.get(patterns.get(i));
            Integer id2 = fps.get(duplicates.get(i));
            assertNotNull(id1);
            assertEquals(id1, id2, "identical single-input tuple must reuse same id across rehashes");
            assertTrue(uniqueIds.add(id1), "distinct single-input tuples must never collide onto same id");
        }
        assertEquals(patterns.size(), uniqueIds.size());
    }
}
