package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class V3TagPreviewTest {
    @Test
    void middleMemberClosesAConversionChainAndTheDirectTagAvoidsIt() {
        // A can replenish old, yet old -> B -> next -> A closes an unseeded loop.
        var f = new Conversion(1);
        var plan = f.preview();
        for (var p : f.graph.patternsFor("old"))
            assertEquals(!p.inputs().getFirst().key().equals("A"), f.bind(plan, p) != null);
        assertFalse(f.safe(plan));

        var chosen = f.choose(plan, new CraftPlannerV3.Budget(1024));
        assertFalse(chosen.feasible());
        assertEquals(Map.of("next", 1L), chosen.missing());
        assertEquals(Map.of(f.finish, 1L, f.a, 1L), chosen.firings());
        assertEquals(Map.of("red", 1L), chosen.usedStock());
        assertTrue(f.safe(chosen));
        for (var p : f.graph.patternsFor("next")) assertNotNull(f.bind(chosen, p));
        assertEquals(Map.of("old", 1L), plan.missing());
        assertEquals(4, plan.firings().size());

        var tiny = new CraftPlannerV3.Budget(2);
        assertSame(plan, f.choose(plan, tiny));
        assertTrue(tiny.refused);
        assertTrue(tiny.used <= 2);
    }

    @Test
    void trimCountsOnlyNeededSideCreditsForTwoProjectionsOfOnePhysicalRecipe() {
        var f = new Conversion(100_000);
        var source = new Object();
        var u = new CraftPattern<>("U", 1, List.of(of("ore", 1)), List.of(CraftOutput.of("V", 2)), source);
        var v = new CraftPattern<>("V", 2, List.of(of("ore", 1)), List.of(CraftOutput.of("U", 1)), source);
        f.finish = new CraftPattern<>("X", 1, List.of(of("A", 1), of("U", 2), of("V", 6)), "finish");
        f.graph = f.builder.pattern(u).pattern(v).pattern(f.finish).stock("ore", 300_000).build();
        f.counts.put(u, 200_000L);
        f.counts.put(v, 100_000L);
        var chosen = f.choose(f.preview(), new CraftPlannerV3.Budget(1024));
        assertEquals(Map.of("next", 100_000L), chosen.missing());
        assertEquals(200_000L, chosen.firings().get(u));
        assertEquals(100_000L, chosen.firings().get(v));
        assertEquals(300_000L, chosen.usedStock().get("ore"));
        for (var p : f.graph.patternsFor("next")) assertNotNull(f.bind(chosen, p));
    }

    @Test
    void bindingsFromTwoTagsCanCreateACycleOnlyTogether() {
        var x = new CraftPattern<>("X", 1, List.of(of("A", 1), of("B", 1)), "assembly");
        var a = new CraftPattern<>("A", 1, List.of(of("left", 1)), "A");
        var b = new CraftPattern<>("B", 1, List.of(of("right", 1)), "B");
        var graph = CraftGraph.<String>builder().pattern(x).pattern(a).pattern(b)
                .pattern(CraftPattern.tagConversion("B", "left", "left-B"))
                .pattern(CraftPattern.tagConversion("L", "left", "left-L"))
                .pattern(CraftPattern.tagConversion("A", "right", "right-A"))
                .pattern(CraftPattern.tagConversion("R", "right", "right-R")).build();
        var counts = Map.of(x, 1L, a, 1L, b, 1L);
        assertTrue(V3TagPreview.safeBindings(graph.withAdditionalStock(Map.of("left", 1L)),
                "X", 1, counts, Map.of("right", 1L), new CraftPlannerV3.Budget(128)));
        assertTrue(V3TagPreview.safeBindings(graph.withAdditionalStock(Map.of("right", 1L)),
                "X", 1, counts, Map.of("left", 1L), new CraftPlannerV3.Budget(128)));
        assertFalse(V3TagPreview.safeBindings(graph, "X", 1, counts,
                Map.of("left", 1L, "right", 1L), new CraftPlannerV3.Budget(128)));
    }

    @Test
    void bundlesUsePhysicalQuantitiesAndCannotReplenishFromTheTarget() {
        var x = new CraftPattern<>("X", 1, List.of(of("tag", 1)), "assembly");
        var builder = CraftGraph.<String>builder().pattern(x).pattern(CraftPattern.tagConversion("X", "tag", "target"));
        var graph = builder.build();
        assertFalse(V3TagPreview.safeBindings(graph, "X", 3, Map.of(x, 3L), Map.of("tag", 3L),
                new CraftPlannerV3.Budget(128)));
        var bundled = builder.pattern(CraftPattern.tagConversion("ore", 4, "tag", "ore")).build();
        assertTrue(V3TagPreview.safeBindings(bundled, "X", 3, Map.of(x, 3L), Map.of("tag", 3L),
                new CraftPlannerV3.Budget(128)));
        long huge = Sat.SAT / 2;
        assertFalse(V3TagPreview.safeBindings(bundled, "X", huge, Map.of(x, huge), Map.of("tag", huge),
                new CraftPlannerV3.Budget(128)));
    }

    @Test
    void smallDyeCyclesKeepTheValidatedShortageAndUseExistingColorsFirst() {
        for (int colors : List.of(2, 3, 10)) {
            int tag = 2 * colors;
            var builder = CraftGraph.<Integer>builder();
            for (int k = 0; k < colors; k++) {
                // Any other color plus this dye can make k. Supplying the target itself
                // through a different color's tag would close the very cycle being cut.
                for (int m = 0; m < colors; m++) if (k != m)
                    builder.pattern(CraftPattern.tagConversion(m, tag + k, null));
                builder.pattern(k, 1, List.of(of(tag + k, 1), of(colors + k, 1))).stock(colors + k, 7);
            }
            var dyed = builder.build();
            var empty = CraftPlannerV3.plan(dyed.withStockLimits(Map.of()), 0, 7);
            assertEquals(Map.of(tag, 7L, colors, 7L), empty.missing());
            for (long have : List.of(0L, 3L)) {
                var graph = dyed.withAdditionalStock(Map.of(1, have));
                var plan = CraftPlannerV3.plan(graph, 0, 7);
                assertFalse(plan.feasible());
                assertEquals(Map.of(tag, 7 - have), plan.missing());
                assertEquals(7, plan.executionCount().longValueExact());
                assertEquals(have, plan.usedStock().getOrDefault(1, 0L));
                for (var route : graph.patternsFor(tag)) {
                    int key = route.inputs().getFirst().key();
                    var filled = graph.withAdditionalStock(Map.of(key, 7 - have));
                    var counts = new HashMap<>(plan.firings());
                    counts.merge(route, 7 - have, Math::addExact);
                    assertNotNull(CraftPlannerV3.replay(filled, counts, 0, 7));
                    assertTrue(CraftPlannerV3.plan(filled, 0, 7).feasible());
                }
            }
        }
    }

    private static final class Conversion {
        final long n;
        final CraftPattern<String> a = new CraftPattern<>("A", 1, List.of(of("next", 1), of("red", 1)), "A");
        final CraftPattern<String> b = new CraftPattern<>("B", 1, List.of(of("old", 1), of("blue", 1)), "B");
        final CraftPattern<String> bind = CraftPattern.tagConversion("B", "next", "B-next");
        final CraftGraph.Builder<String> builder = CraftGraph.<String>builder().pattern(a).pattern(b).pattern(bind)
                .pattern(CraftPattern.tagConversion("C", "next", "C-next"))
                .pattern(CraftPattern.tagConversion("L", "old", "L-old"))
                .pattern(CraftPattern.tagConversion("A", "old", "A-old"))
                .pattern(CraftPattern.tagConversion("R", "old", "R-old"));
        final Map<CraftPattern<String>, Long> counts = new HashMap<>();
        CraftPattern<String> finish = new CraftPattern<>("X", 1, List.of(of("A", 1)), "finish");
        CraftGraph<String> graph;

        Conversion(long n) {
            this.n = n;
            graph = builder.stock("red", n).stock("blue", n).pattern(finish).build();
        }

        CraftPlan<String> preview() {
            counts.putAll(Map.of(finish, n, a, n, b, n, bind, n));
            var supplied = Map.of("old", n);
            var ready = CraftPlannerV3.replay(graph.withAdditionalOrdinaryStock(supplied), counts, "X", n);
            assertNotNull(ready);
            return MissingRefinement.suppliedPlan(graph, ready, supplied, ready);
        }

        CraftPlan<String> bind(CraftPlan<String> plan, CraftPattern<String> p) {
            var actual = new HashMap<>(plan.firings());
            actual.put(p, n);
            return CraftPlannerV3.replay(graph.withAdditionalStock(Map.of(p.inputs().getFirst().key(), n)),
                    actual, "X", n);
        }

        boolean safe(CraftPlan<String> plan) {
            return V3TagPreview.safeBindings(graph, "X", n, plan.firings(), plan.missing(), new CraftPlannerV3.Budget(1024));
        }

        CraftPlan<String> choose(CraftPlan<String> plan, CraftPlannerV3.Budget budget) {
            return V3TagPreview.choose(graph, "X", n, plan, plan, List.of("X", "next", "old"), budget);
        }
    }
}
