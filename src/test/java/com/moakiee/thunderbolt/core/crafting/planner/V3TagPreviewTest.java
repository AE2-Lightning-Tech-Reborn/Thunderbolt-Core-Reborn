package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftInput.of;
import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class V3TagPreviewTest {
    @Test
    void splitChainKeepsAnIndependentProducerWhenMovingTheShortageToTheFinalTag() {
        var stock = new CraftPattern<>("U", 1, List.of(of("raw", 1)), "stock");
        var loop = new CraftPattern<>("U", 1, List.of(of("old", 1)), "loop");
        var a = new CraftPattern<>("A", 1, List.of(of("U", 1)), "A");
        var b = new CraftPattern<>("B", 1, List.of(of("U", 1)), "B");
        var left = CraftPattern.tagConversion("A", "last", "left");
        var right = CraftPattern.tagConversion("B", "last", "right");
        var finish = new CraftPattern<>("X", 1, List.of(of("last", 1)), "finish");
        var graph = CraftGraph.<String>builder().pattern(stock).pattern(loop).pattern(a).pattern(b)
                .pattern(left).pattern(right).pattern(finish).pattern(CraftPattern.tagConversion("A", "old", "cycle"))
                .pattern(CraftPattern.tagConversion("ore", "old", "ore")).stock("raw", 1).build();
        var counts = Map.of(stock, 1L, loop, 1L, a, 1L, b, 1L, left, 1L, right, 1L, finish, 2L);
        var extra = Map.of("old", 1L);
        var ready = CraftPlannerV3.replay(graph.withAdditionalOrdinaryStock(extra), counts, "X", 2);
        assertNotNull(ready);
        var preview = MissingRefinement.suppliedPlan(graph, ready, extra, ready);
        assertFalse(V3TagPreview.safeBindings(graph, "X", 2, counts, extra, new CraftPlannerV3.Budget(512)));
        var shorter = V3TagPreview.shorten(graph, "X", 2, preview, List.of("X", "last", "A", "B", "U", "old"),
                new CraftPlannerV3.Budget(512), true);
        assertEquals(Map.of("last", 1L), shorter.missing());
        assertEquals(Map.of(stock, 1L, b, 1L, right, 1L, finish, 2L), shorter.firings());
        for (var route : graph.patternsFor("last")) {
            var filled = graph.withAdditionalStock(Map.of(route.inputs().getFirst().key(), 1L));
            var actual = new HashMap<>(shorter.firings());
            actual.merge(route, 1L, Math::addExact);
            assertNotNull(CraftPlannerV3.replay(filled, actual, "X", 2));
        }
    }

    @Test
    void replacingAllMissingConversionsNeedsAReplayedPlanAndCannotConsumeTheRequestedOutput() {
        var a = CraftPattern.tagConversion("A", "metal", "a");
        var b = CraftPattern.tagConversion("B", "metal", "b");
        var x = CraftPattern.tagConversion("X", "metal", "x");
        var finish = new CraftPattern<>("X", 1, List.of(of("metal", 1)), "finish");
        var graph = CraftGraph.<String>builder().pattern(a).pattern(x).pattern(b).pattern(finish)
                .stock("B", 5).stock("X", 5).build();
        var preview = CraftPlannerV3.replay(graph, Map.of(a, 5L, finish, 5L), "X", 10, true);
        assertNotNull(preview);
        var result = V3TagPreview.choose(graph, "X", 10, preview, preview,
                List.of("X", "metal", "A", "B"), new CraftPlannerV3.Budget(256));
        assertTrue(result.feasible());
        assertTrue(result.missing().isEmpty());
        assertEquals(Map.of("X", 5L, "B", 5L), result.usedStock());
        assertEquals(Map.of(b, 5L, finish, 5L), result.firings());
        assertNotNull(CraftPlannerV3.replay(graph, result.firings(), "X", 10));
    }

    @Test
    void spareMembersReplaceMissingBundlesWithoutSpendingDirectInputsOrSharedStockTwice() {
        var light = CraftPattern.tagConversion("A", 2, "light", "a-light");
        var dark = CraftPattern.tagConversion("A", 2, "dark", "a-dark");
        var altLight = CraftPattern.tagConversion("B", 3, "light", "b-light");
        var altDark = CraftPattern.tagConversion("B", 3, "dark", "b-dark");
        var finish = new CraftPattern<>("X", 1, List.of(of("light", 100), of("dark", 100), of("B", 7)), "finish");
        var graph = CraftGraph.<String>builder().pattern(light).pattern(dark).pattern(altLight).pattern(altDark)
                .pattern(finish).stock("B", 7 + 3 * 160 + 2).build();
        var counts = Map.of(light, 100L, dark, 100L, finish, 1L);
        var preview = CraftPlannerV3.replay(graph, counts, "X", 1, true);
        assertNotNull(preview);
        assertEquals(Map.of("A", 400L), preview.missing());
        var order = List.of("X", "light", "dark", "A", "B");
        var result = V3TagPreview.choose(graph, "X", 1, preview, preview, order, new CraftPlannerV3.Budget(512));
        assertEquals(Map.of("A", 80L), result.missing());
        assertEquals(Map.of("B", 487L), result.usedStock());
        assertEquals(160L, result.firings().get(altLight) + result.firings().get(altDark));
        assertNotNull(CraftPlannerV3.replay(graph.withAdditionalOrdinaryStock(result.missing()), result.firings(), "X", 1));
        assertSame(preview, V3TagPreview.choose(graph, "X", 1, preview, preview, order, new CraftPlannerV3.Budget(3)));
    }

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
