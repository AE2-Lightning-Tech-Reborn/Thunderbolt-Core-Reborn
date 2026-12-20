package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.PrintWriter;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;

/**
 * Offline CRAFT_LESS walk over a frozen AWR sample. Each order owns one session.
 * A successful probe must execute using the original recipe IDs and the reported
 * withdrawals. This checks the planner, without AE2 host conversion or a tick deadline.
 */
public final class PartialSampleProbe {
    private final CraftPlannerV3.Session<Integer> session = new CraftPlannerV3.Session<>();
    private final AwrBench.InputGraph input;
    private final CraftGraph<Integer> graph;
    private final int target;
    private int work, probes, replays;
    private int firstWork;
    private CraftPlannerV3.Status firstStatus;
    private CraftPlannerV3.Path firstPath;
    private BigInteger firstCost;

    private PartialSampleProbe(AwrBench.InputGraph input, CraftGraph<Integer> graph, int target) {
        this.input = input;
        this.graph = graph;
        this.target = target;
    }

    private boolean probe(long amount, boolean recall) {
        var result = CraftPlannerV3.solve(graph, target, amount, session);
        var plan = result.planning().plan();
        work = Math.addExact(work, result.searchWork());
        probes++;
        if (result.searchWork() < 0 || work > CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET
                || result.searchWork() != result.planning().diagnostics().consumedSearchBudget())
            throw new AssertionError("invalid shared work at " + amount);
        if (recall && (!plan.feasible() || result.searchWork() != 0 || result.path() != CraftPlannerV3.Path.REUSED))
            throw new AssertionError("lost cached witness at " + amount);
        if (plan.feasible() != (result.status() == CraftPlannerV3.Status.FEASIBLE))
            throw new AssertionError("inconsistent status at " + amount);
        if (probes == 1) {
            firstWork = result.searchWork();
            firstStatus = result.status();
            firstPath = result.path();
        }
        if (!plan.feasible()) return false;
        if (!plan.supported() || !plan.missing().isEmpty() || !plan.usedReusableStock().isEmpty()
                || plan.usedStock().entrySet().stream().anyMatch(e -> e.getValue() <= 0
                        || e.getValue() > graph.stock(e.getKey())))
            throw new AssertionError("invalid withdrawal at " + amount);
        BigInteger cost = BigInteger.ZERO;
        for (var entry : plan.firings().entrySet()) {
            var pattern = entry.getKey();
            if (entry.getValue() <= 0 || !(pattern.source() instanceof AwrBench.PhysicalRecipe recipe)
                    || graph.patternsFor(pattern.output()).stream().noneMatch(p -> p == pattern)
                    || recipe.id() < 0 || recipe.id() >= input.originals().size()
                    || input.originals().get(recipe.id()) != recipe)
                throw new AssertionError("invalid firing at " + amount);
            cost = cost.add(BigInteger.valueOf(entry.getValue()).multiply(BigInteger.valueOf(recipe.executionCost())));
        }
        if (!cost.equals(plan.executionCount())) throw new AssertionError("inconsistent cost at " + amount);
        String replay = AwrBench.replay(input, AwrBench.physicalFirings(plan), plan.usedStock(), target, amount);
        if (!"pass".equals(replay)) throw new AssertionError("replay at " + amount + " returned " + replay);
        if (probes == 1) firstCost = cost;
        replays++;
        return true;
    }

    private long walk(long requested) {
        session.preparePartial(requested);
        if (probe(requested, false)) return requested;
        long maximum = session.maximumBelow(requested);
        if (maximum > 0) {
            probe(maximum, true);
            return maximum;
        }
        long crafted = 0;
        for (long bit = Long.highestOneBit(requested); bit > 0; bit >>>= 1) {
            if (bit >= requested - crafted) continue;
            if (probe(crafted + bit, false)) crafted += bit;
        }
        long certified = session.certifiedAmountBelow(requested);
        if (certified <= crafted) return crafted;
        probe(certified, true);
        return certified;
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 1) throw new IllegalArgumentException("expected one prepared config");
        var cfg = AwrBench.JSON.fromJson(Files.readString(Path.of(args[0])), JsonObject.class);
        if (!"all".equals(cfg.get("output_anchors").getAsString())
                || !"additional".equals(cfg.get("target_stock_policy").getAsString())
                || !"tb-v3".equals(cfg.get("config").getAsString()))
            throw new IllegalArgumentException("expected V3, all anchors and additional demand");
        var input = AwrBench.readGraph(Path.of(cfg.get("input_path").getAsString()), true);
        var queries = AwrBench.readQueries(Path.of(cfg.get("targets_path").getAsString()), input.nItems());
        var builder = CraftGraph.<Integer>builder();
        input.recipes().forEach(builder::pattern);
        var recipes = builder.build();
        var graphs = new HashMap<String, CraftGraph<Integer>>();
        for (var entry : cfg.getAsJsonObject("stock_paths").entrySet()) {
            var stock = AwrBench.readStock(Path.of(entry.getValue().getAsString()), input.nItems());
            graphs.put(entry.getKey(), AwrBench.stockView(input, recipes, stock));
        }
        try (var out = new PrintWriter(cfg.get("output_path").getAsString(), StandardCharsets.UTF_8)) {
            for (var request : AwrBench.selectRequests(cfg, queries)) {
                var graph = graphs.get(request.stock());
                int target = request.query().target();
                long amount = request.query().amount();
                long initial = graph.stock(target);
                var trial = new PartialSampleProbe(input, graph, target);
                long delivered;
                try {
                    delivered = trial.walk(Math.addExact(initial, amount));
                } catch (AssertionError e) {
                    throw new AssertionError(request.toString(), e);
                }
                var row = new JsonObject();
                row.addProperty("dataset", cfg.get("dataset").getAsString());
                row.addProperty("stock", request.stock());
                row.addProperty("target", target + 1);
                row.addProperty("amount", amount);
                row.addProperty("target_stock", initial);
                row.addProperty("delivered", delivered);
                row.addProperty("probes", trial.probes);
                row.addProperty("replays", trial.replays);
                row.addProperty("work", trial.work);
                row.addProperty("first_work", trial.firstWork);
                row.addProperty("first_status", trial.firstStatus.name());
                row.addProperty("first_path", trial.firstPath.name());
                if (trial.firstCost != null) row.addProperty("first_cost", trial.firstCost);
                out.println(row);
            }
            if (out.checkError()) throw new IOException("could not write results");
        }
    }
}
