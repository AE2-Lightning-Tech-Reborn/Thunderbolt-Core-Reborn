package com.moakiee.thunderbolt.core.crafting.planner;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** AWR industrial orders. See large-quantity.md for generation, proof and replay. */
public final class LargeQuantityProbe {
    private static final boolean DUAL = Boolean.getBoolean("probe.dual");
    private static final boolean EXTENDED = Boolean.getBoolean("probe.extended");
    private static final int[] SEEDS = {17, 7919, 42683, 20261108};

    // Each pair specifies the exact ceiling and how much more to request.
    private static int[][] cases(int scale) {
        if (!EXTENDED) return scale == 4
                ? new int[][] {{17, 6}, {997, 34}, {4093, 37}, {65521, 997}, {999983, 317}}
                : new int[][] {{17, 6}, {997, 34}, {4093, 37}};
        return scale == 4
                ? new int[][] {{1, 3}, {2, 411}, {11, 879}, {251, 791}, {1003, 300}, {4095, 1},
                        {13001, 1738}, {29993, 7587}, {131071, 513}, {162583, 67032}, {519217, 3373}, {999999, 1533}}
                : new int[][] {{1, 3}, {2, 411}, {11, 879}, {251, 791}, {334, 3}, {453, 103},
                        {512, 60}, {1003, 300}, {1843, 201}, {2012, 1181}, {3121, 782}, {4095, 1}};
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("expected the generated dataset directory");
        System.out.println("dataset,cases,probes,feasibleReplays,peakSharedWork");
        for (int seed : SEEDS) for (int scale = 2; scale <= 4; scale++) {
            String name = "industrial-pack-s" + scale + "-seed" + seed;
            String prefix = Path.of(args[0], Integer.toString(seed), name).toString();
            try {
                new LargeQuantityProbe().run(name, prefix, scale);
            } catch (AssertionError e) {
                throw new AssertionError(name, e);
            }
        }
    }

    private int cases, probes, replays, peak;

    private void run(String name, String prefix, int scale) throws Exception {
        var input = AwrBench.readGraph(Path.of(prefix + ".bin"));
        var stock = AwrBench.readStock(Path.of(prefix + ".stock.power-cut.tsv"), input.nItems());
        var supplied = AwrBench.readStock(Path.of(prefix + ".stock.warehouse.tsv"), input.nItems());
        if (!supplied.entrySet().containsAll(stock.entrySet())) throw new AssertionError("stock mismatch");
        supplied.keySet().removeAll(stock.keySet());
        if (supplied.size() != 1) throw new AssertionError("expected one disconnected energy supply");
        int cell = supplied.keySet().iterator().next();
        var targets = new LinkedHashSet<Integer>();
        for (var query : AwrBench.readQueries(Path.of(prefix + ".targets.tsv"), input.nItems()))
            targets.add(query.target());
        if (targets.size() != 8) throw new AssertionError("incomplete target list");
        int second = input.nItems();
        if (DUAL) input = addSecondSupply(input, targets, cell, second);
        var builder = CraftGraph.<Integer>builder();
        input.recipes().forEach(builder::pattern);
        var base = builder.build().withAdditionalStock(stock);
        var power = prices(base, targets, cell);
        var material = DUAL ? prices(base, targets, second) : Map.<Integer, Long>of();

        for (int target : targets) for (int[] pair : cases(scale)) {
            int ceiling = pair[0], request = ceiling + pair[1];
            long needed = power.get(target) * ceiling;
            if (DUAL) {
                long other = material.get(target) * ceiling;
                long extra = 1 + pair[1] / 2;
                check(input, base, target, ceiling, request, Map.of(cell, needed, second, other));
                check(input, base, target, ceiling, request, Map.of(cell, needed + extra * power.get(target), second, other));
                check(input, base, target, ceiling, request, Map.of(cell, needed, second, other + extra * material.get(target)));
            } else check(input, base, target, ceiling, request, Map.of(cell, needed));
        }
        System.out.printf("%s,%d,%d,%d,%d%n", name, cases, probes, replays, peak);
    }

    // Independent upper bound. Only the supply and prior end products have a positive
    // weight. All producing routes, including any side-output anchors, must respect it.
    private static Map<Integer, Long> prices(CraftGraph<Integer> graph, Set<Integer> targets, int supply) {
        if (!graph.patternsFor(supply).isEmpty() || graph.stock(supply) != 0) throw new AssertionError("supply");
        var weights = new HashMap<Integer, Long>();
        weights.put(supply, 1L);
        for (int key : targets) {
            if (graph.stock(key) != 0 || graph.patternsFor(key).isEmpty()) throw new AssertionError("target");
            long price = 0;
            for (var route : graph.patternsFor(key)) {
                long charge = 0;
                for (var slot : route.inputs()) charge = Math.addExact(charge,
                        Math.multiplyExact(slot.amount(), weights.getOrDefault(slot.key(), 0L)));
                long unit = charge / route.outputAmount();
                if (!route.byproducts().isEmpty() || charge % route.outputAmount() != 0 || unit <= 0
                        || price != 0 && price != unit) throw new AssertionError("no uniform charge for " + key);
                price = unit;
            }
            weights.put(key, price);
        }
        weights.remove(supply);
        return weights;
    }

    // Require an additional raw material at the first end-product tier. Higher
    // tiers pay through their child. Replay receives the same modified recipes.
    private static AwrBench.InputGraph addSecondSupply(AwrBench.InputGraph input, Set<Integer> targets,
            int cell, int second) {
        var originals = new ArrayList<>(input.originals());
        var routes = new ArrayList<CraftPattern<Integer>>(input.recipes().size());
        for (var route : input.recipes()) {
            if (!targets.contains(route.output()) || route.inputs().stream().anyMatch(s -> targets.contains(s.key()))) {
                routes.add(route);
                continue;
            }
            if (!route.byproducts().isEmpty()) throw new AssertionError("unexpected assembly side output");
            var slots = new ArrayList<>(route.inputs());
            var energy = slots.stream().filter(s -> s.key() == cell).findFirst().orElseThrow();
            slots.add(CraftInput.of(second, energy.amount()));
            var source = (AwrBench.PhysicalRecipe) route.source();
            var modified = new AwrBench.PhysicalRecipe(source.id(), slots, source.outputs(), source.executionCost());
            originals.set(source.id(), modified);
            routes.add(CraftPattern.weighted(route.output(), route.outputAmount(), slots, List.of(),
                    modified, source.executionCost()));
        }
        return new AwrBench.InputGraph(input.nReal(), input.nItems() + 1, originals, routes);
    }

    private void check(AwrBench.InputGraph input, CraftGraph<Integer> base, int target, int ceiling,
            int request, Map<Integer, Long> supplies) {
        var graph = base.withAdditionalStock(supplies);
        try {
            // Establish a concrete witness in a fresh session before testing shared probes.
            verify(input, graph, target, ceiling, ceiling, new CraftPlannerV3.Session<>());
            verify(input, graph, target, ceiling + 1, ceiling, new CraftPlannerV3.Session<>());
            var session = new CraftPlannerV3.Session<Integer>();
            session.preparePartial(request);
            int work = verify(input, graph, target, request, ceiling, session).searchWork();
            int crafted = 0;
            for (int bit = Integer.highestOneBit(request); bit > 0; bit /= 2) {
                int amount = crafted + bit;
                if (amount >= request) continue;
                var result = verify(input, graph, target, amount, ceiling, session);
                work = Math.addExact(work, result.searchWork());
                if (result.planning().plan().feasible()) crafted = amount;
            }
            long certified = session.certifiedAmountBelow(request);
            if (crafted != ceiling || certified != ceiling || work > CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET)
                throw new AssertionError("crafted=" + crafted + " certified=" + certified + " work=" + work);
            peak = Math.max(peak, work);
            cases++;
        } catch (AssertionError e) {
            throw new AssertionError("target=" + (target + 1) + " max=" + ceiling + " request=" + request
                    + " supply=" + AwrBench.handles(supplies), e);
        }
    }

    private CraftPlannerV3.Result<Integer> verify(AwrBench.InputGraph input, CraftGraph<Integer> graph,
            int target, int amount, int ceiling, CraftPlannerV3.Session<Integer> session) {
        var result = CraftPlannerV3.solve(graph, target, amount, session);
        probes++;
        var plan = result.planning().plan();
        if (plan.feasible() != (amount <= ceiling) || plan.feasible() != (result.status() == CraftPlannerV3.Status.FEASIBLE))
            throw new AssertionError("amount=" + amount + " status=" + result.status() + " path=" + result.path());
        if (plan.feasible()) {
            if (!plan.supported() || !plan.missing().isEmpty()
                    || plan.firings().values().stream().anyMatch(n -> n <= 0)
                    || plan.usedStock().entrySet().stream().anyMatch(e -> e.getValue() < 0 || e.getValue() > graph.stock(e.getKey())))
                throw new AssertionError("invalid plan for " + amount);
            String replay = AwrBench.replay(input, AwrBench.physicalFirings(plan), plan.usedStock(), target, amount);
            if (!"pass".equals(replay)) throw new AssertionError("amount=" + amount + " replay=" + replay);
            replays++;
        }
        return result;
    }
}
