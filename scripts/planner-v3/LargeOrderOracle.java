package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.TagOracle.B;
import static com.moakiee.thunderbolt.core.crafting.planner.TagOracle.T;
import static com.moakiee.thunderbolt.core.crafting.planner.TagOracle.V;
import static com.moakiee.thunderbolt.core.crafting.planner.TagOracle.X;

import com.moakiee.thunderbolt.core.crafting.planner.TagOracle.Family;
import com.moakiee.thunderbolt.core.crafting.planner.TagOracle.Request;
import com.moakiee.thunderbolt.core.crafting.planner.TagOracle.Verdict;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Embed TagOracle's exhaustively solvable recipes in graphs above the scan limit.
 * Each additional route ends at an unavailable key, so the set of solutions cannot change.
 */
public final class LargeOrderOracle {
    private static final boolean SHARED = Boolean.getBoolean("oracle.shared");
    private static final boolean ROWS = Boolean.getBoolean("oracle.rows");
    private static final int WIDTH = CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK;
    private static final int[] GOALS = {2, 3, 1, 2};
    private static final CraftPattern<Integer> DIRECT = broad(X, 99);
    private static final CraftPattern<Integer> END = broad(99, 100);
    private static final CraftPattern<Integer> DEEP_END = broad(145, 150);
    private static final CraftPattern<Integer> BLOCKED =
            new CraftPattern<>(X, 1, List.of(CraftInput.of(99, 1)), new Object());

    private static CraftPattern<Integer> broad(int output, int input) {
        return new CraftPattern<>(output, 1, Collections.nCopies(WIDTH, CraftInput.of(input, 1)), new Object());
    }

    private enum Shape {
        WIDE, DEEP, REPEATED, ALTERNATIVES;

        CraftGraph<Integer> graph(Request request, Map<CraftPattern<Integer>, Integer> ids) {
            var builder = CraftGraph.<Integer>builder();
            int[] stock = request.stock();
            for (int i = 0; i < request.recipes().size(); i++) {
                var pattern = request.recipes().get(i).pattern(i, request.split());
                builder.pattern(pattern);
                if ((i + stock[X] + stock[B]) % 3 == 0) builder.pattern(pattern);
                ids.put(pattern, i);
            }
            for (int k = 0; k < stock.length; k++) if (stock[k] > 0) builder.stock(k, stock[k]);
            switch (this) {
                case WIDE -> builder.pattern(DIRECT);
                case DEEP -> {
                    builder.pattern(BLOCKED);
                    for (int k = 99; k < 145; k++) builder.pattern(k, 1, List.of(CraftInput.of(k + 1, 1)));
                    builder.pattern(DEEP_END);
                }
                case REPEATED -> {
                    for (int i = 0; i < 500; i++) builder.pattern(BLOCKED);
                    builder.pattern(END);
                }
                case ALTERNATIVES -> {
                    for (int i = 0; i < 400; i++) builder.pattern(X, 1, List.of(CraftInput.of(99 + i, 1)));
                    builder.pattern(END);
                }
            }
            return builder.build();
        }
    }

    private static final class Totals {
        int orders, probes, feasible, missed, firstMissed, below, cached, refills, refillMissed, peak;
        long units, work;

        void report(long seed) {
            System.err.printf("seed=%d shared=%s sessions=%d probes=%d feasible=%d missed=%d firstMissed=%d "
                            + "below=%d units=%d cached=%d refills=%d refillMissed=%d peak=%d work=%d%n",
                    seed, SHARED, orders, probes, feasible, missed, firstMissed, below, units, cached,
                    refills, refillMissed, peak, work);
        }
    }

    private final Totals totals;
    private final Request request;
    private final Map<Integer, int[]> solutions;
    private final Map<CraftPattern<Integer>, Integer> ids = new IdentityHashMap<>();
    private final CraftGraph<Integer> graph;
    private final String name;
    private int work;

    private LargeOrderOracle(Totals totals, Shape shape, Family family, int index,
            Request request, Map<Integer, int[]> solutions) {
        this.totals = totals;
        this.request = request;
        this.solutions = solutions;
        this.graph = shape.graph(request, ids);
        this.name = shape + "," + family + "," + index;
    }

    private void run() {
        if (SHARED) {
            var session = new CraftPlannerV3.Session<Integer>();
            int best = 0, exact = 0;
            for (int i = 0; i < GOALS.length; i++) {
                int goal = GOALS[i];
                var verdict = probe(session, goal, i == 0);
                if (verdict == Verdict.OK) best = Math.max(best, goal);
                if (solutions.get(goal) != null) exact = Math.max(exact, goal);
                if (ROWS) System.out.printf("%s,%d,%d,%s,%d%n", name, i, goal, verdict, work);
            }
            finish(best, exact);
            return;
        }
        for (int requested = 4; requested >= 1; requested--) {
            var session = new CraftPlannerV3.Session<Integer>();
            work = 0;
            session.preparePartial(requested);
            var first = probe(session, requested, true);
            // An ordinary standalone order has no partial-search hint. Check it on a
            // separate budget and keep its work out of the CRAFT_LESS counters.
            var direct = CraftPlannerV3.solve(graph, X, requested);
            if (check(direct, requested) != first || direct.searchWork() != work)
                throw new AssertionError("standalone order and first partial probe differ");
            int crafted = first == Verdict.OK ? requested : 0;
            if (crafted == 0) {
                for (int bit = Integer.highestOneBit(requested); bit > 0; bit /= 2) {
                    int goal = crafted + bit;
                    if (goal < requested && probe(session, goal, false) == Verdict.OK) crafted = goal;
                }
            }
            int certified = Math.toIntExact(session.certifiedAmountBelow(requested));
            if (certified > 0) {
                var recall = CraftPlannerV3.solve(graph, X, certified, session);
                if (recall.searchWork() != 0 || check(recall, certified) != Verdict.OK)
                    throw new AssertionError("cached witness changed");
                totals.cached++;
                crafted = Math.max(crafted, certified);
            }
            int exact = requested;
            while (exact > 0 && solutions.get(exact) == null) exact--;
            finish(crafted, exact);
            if (ROWS) System.out.printf("%s,%d,%d,%d,%s,%d%n", name, requested, exact, crafted, first, work);
        }
    }

    private void finish(int crafted, int exact) {
        if (crafted > exact) throw new AssertionError("quantity above reference");
        totals.orders++;
        if (crafted < exact) totals.below++;
        totals.units += crafted;
        totals.work += work;
        totals.peak = Math.max(totals.peak, work);
    }

    private Verdict probe(CraftPlannerV3.Session<Integer> session, int goal, boolean first) {
        var result = CraftPlannerV3.solve(graph, X, goal, session);
        var verdict = check(result, goal);
        work += result.searchWork();
        if (result.searchWork() < 0 || work > CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET)
            throw new AssertionError("shared budget exceeded");
        totals.probes++;
        if (verdict == Verdict.OK) totals.feasible++;
        else {
            if (verdict == Verdict.MISS) {
                totals.missed++;
                if (first) totals.firstMissed++;
            }
            checkPreview(result.planning().plan(), goal, SHARED || first);
        }
        return verdict;
    }

    private Verdict check(CraftPlannerV3.Result<Integer> result, int goal) {
        if (result.status() == CraftPlannerV3.Status.PROVEN_INFEASIBLE)
            throw new AssertionError("negative proof on an incomplete graph");
        switch (result.path()) {
            case FRONTIER, CUTOFF, REUSED, SKIPPED, STOCK -> {}
            case SUPPLY -> {
                if (!result.attempts().contains(CraftPlannerV3.Path.FRONTIER)
                        || !result.attempts().contains(CraftPlannerV3.Path.SUPPLY)
                        || !result.planning().plan().feasible())
                    throw new AssertionError("supply result without a frontier witness");
            }
            case OPTIMIZED -> {
                if (!result.attempts().contains(CraftPlannerV3.Path.FRONTIER)
                        || !result.planning().plan().feasible())
                    throw new AssertionError("optimized result without a frontier witness");
            }
            default -> throw new AssertionError("expected large-graph path, got " + result.path());
        }
        var checked = TagOracle.classify(request, goal, result, ids, solutions);
        if (checked.verdict().noteworthy() && checked.verdict() != Verdict.MISS) throw new AssertionError(checked);
        return checked.verdict();
    }

    private void checkPreview(CraftPlan<Integer> plan, int goal, boolean refill) {
        if (!plan.supported() || !plan.usedReusableStock().isEmpty() || plan.missing().isEmpty())
            throw new AssertionError("invalid ordinary shortage");
        for (var draw : plan.usedStock().entrySet())
            if (draw.getValue() <= 0 || draw.getValue() > graph.stock(draw.getKey()))
                throw new AssertionError("invalid withdrawal " + draw);
        if (plan.firings().isEmpty()) {
            long taken = plan.usedStock().getOrDefault(X, 0L);
            if (taken != graph.stock(X) || !plan.missing().equals(Map.of(X, goal - taken)))
                throw new AssertionError("invalid fallback");
            return;
        }
        if (plan.missing().keySet().stream().anyMatch(k -> k >= 99)) {
            checkBlocked(plan, goal);
            return;
        }
        int[] stock = request.stock().clone();
        var draw = new HashMap<>(plan.usedStock());
        for (var entry : plan.missing().entrySet()) {
            int key = entry.getKey();
            long n = entry.getValue();
            if (key <= X || key >= stock.length || key >= T && key <= V || n <= 0 || n > 100_000)
                throw new AssertionError("invalid shortage " + entry);
            stock[key] += (int) n;
            draw.merge(key, n, Long::sum);
        }
        var supplied = new Request(stock, request.recipes(), request.split());
        var funded = new CraftPlan<>(true, true, plan.firings(), draw, Map.of(), Map.of(),
                plan.grossDemand(), plan.itemsProcessed(), false);
        var checked = TagOracle.checkPlan(supplied, goal, funded, ids);
        if (checked.verdict() != Verdict.OK) throw new AssertionError("invalid preview " + checked);
        if (refill) {
            totals.refills++;
            var fresh = CraftPlannerV3.solve(graph.withAdditionalStock(plan.missing()), X, goal);
            if (fresh.status() == CraftPlannerV3.Status.PROVEN_INFEASIBLE)
                throw new AssertionError("false negative after refill");
            var candidate = fresh.planning().plan();
            if (!candidate.feasible()) totals.refillMissed++;
            else if (TagOracle.checkPlan(supplied, goal, candidate, ids).verdict() != Verdict.OK)
                throw new AssertionError("invalid fresh plan");
        }
    }

    // Each dummy route consumes an unbranched chain of unit recipes or a broad final step.
    private void checkBlocked(CraftPlan<Integer> plan, int goal) {
        long need = goal - graph.stock(X);
        if (plan.usedStock().getOrDefault(X, 0L) != graph.stock(X) || need <= 0)
            throw new AssertionError("invalid blocked route");
        int key = X;
        for (int i = 0; i < plan.firings().size(); i++) {
            int output = key;
            var pattern = plan.firings().keySet().stream().filter(p -> p.output() == output)
                    .findFirst().orElseThrow();
            if (ids.containsKey(pattern) || !graph.patternsFor(key).contains(pattern)
                    || plan.firings().get(pattern) != need)
                throw new AssertionError("invalid blocked count");
            key = pattern.inputs().getFirst().key();
            need = Math.multiplyExact(need, pattern.inputs().size());
        }
        if (!plan.missing().equals(Map.of(key, need))) throw new AssertionError("invalid blocked shortage");
    }

    public static void main(String[] args) {
        long seed = Long.parseLong(System.getProperty("oracle.seed", "19775531"));
        int limit = Integer.parseInt(System.getProperty("oracle.limit", "64"));
        if (limit <= 0) throw new IllegalArgumentException("invalid oracle.limit");
        if (ROWS) System.out.println(SHARED ? "shape,family,index,probe,goal,verdict,work"
                : "shape,family,index,requested,exact,delivered,first,work");
        var totals = new Totals();
        for (var family : Family.values()) {
            var random = new Random(seed);
            for (int i = 0; i < limit; i++) {
                var request = TagOracle.generate(family, random, true);
                var solutions = new HashMap<Integer, int[]>();
                for (int goal = 1; goal <= 4; goal++) solutions.put(goal, TagOracle.witness(request, goal));
                for (var shape : Shape.values()) {
                    var audit = new LargeOrderOracle(totals, shape, family, i, request, solutions);
                    try {
                        audit.run();
                    } catch (AssertionError e) {
                        throw new AssertionError("seed=" + seed + " case=" + audit.name + " " + request.recipes(), e);
                    }
                }
            }
        }
        totals.report(seed);
    }
}
