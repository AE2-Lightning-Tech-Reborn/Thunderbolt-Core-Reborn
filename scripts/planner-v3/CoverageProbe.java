package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.gson.JsonObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Screen unresolved real AWR requests with the opt-in independent ranked CP-SAT solver. */
public final class CoverageProbe {
    public static void main(String[] args) throws Exception {
        if (args.length == 0) throw new IllegalArgumentException("expected AWR benchmark config files");
        if (!CpSatIntegerLinearSolver.initializeFromTestClasspath())
            throw new IllegalStateException("CP-SAT test runtime unavailable", CpSatIntegerLinearSolver.loadFailure());
        Set<String> filter = Set.of(System.getProperty("coverage.requests", "").split(","));
        if (filter.isEmpty() || filter.contains("")) throw new IllegalArgumentException("set coverage.requests");
        System.out.println("dataset,stock,target,amount,status,branches,ms,feasible,firings,cost,v3_replay,physical_replay");
        for (String file : args) run(Path.of(file), filter);
    }

    private static void run(Path configPath, Set<String> filter) throws Exception {
        JsonObject config = AwrBench.JSON.fromJson(Files.readString(configPath), JsonObject.class);
        var input = AwrBench.readGraph(Path.of(config.get("input_path").getAsString()), true);
        var queries = AwrBench.readQueries(Path.of(config.get("targets_path").getAsString()), input.nItems());
        var requests = AwrBench.selectRequests(config, queries);
        var graphs = new LinkedHashMap<String, CraftGraph<Integer>>();
        var stocks = new LinkedHashMap<String, Map<Integer, Long>>();
        for (var entry : config.getAsJsonObject("stock_paths").entrySet()) {
            var stock = AwrBench.readStock(Path.of(entry.getValue().getAsString()), input.nItems());
            var builder = CraftGraph.<Integer>builder();
            input.recipes().forEach(builder::pattern);
            stock.forEach(builder::stock);
            graphs.put(entry.getKey(), builder.build());
            stocks.put(entry.getKey(), stock);
        }
        for (var request : requests) {
            var query = request.query();
            String key = config.get("dataset").getAsString() + "/" + request.stock() + "/"
                    + (query.target() + 1) + "/" + query.amount();
            if (!filter.contains(key)) continue;
            long amount = query.amount();
            if (config.get("target_stock_policy").getAsString().equals("additional"))
                amount = Math.addExact(amount, stocks.get(request.stock()).getOrDefault(query.target(), 0L));
            var graph = graphs.get(request.stock());
            long start = System.nanoTime();
            try (var deadline = PlanningCancellation.limitOptionalWork(8_000_000_000L)) {
                var result = CpSatRankedFlowSolver.solve(graph, query.target(), amount,
                        new CpSatRankedFlowSolver.PlanningSession());
                var plan = result.plan();
                var replay = plan == null ? null : CraftPlannerV3.replaySmall(graph,
                        plan.firings(), query.target(), amount);
                String physical = plan == null ? "-" : AwrBench.replay(input,
                        AwrBench.physicalFirings(plan), plan.usedStock(), query.target(), amount);
                System.out.printf("%s,%s,%d,%d,%s,%d,%.3f,%s,%d,%s,%s%n", config.get("dataset").getAsString(),
                        request.stock(), query.target() + 1, query.amount(), result.status(), result.branches(),
                        (System.nanoTime() - start) / 1e6, plan != null && plan.feasible(),
                        plan == null ? 0 : plan.firings().size(),
                        plan == null ? "-" : plan.executionCount(), replay == null ? "-" : replay.feasible(), physical);
            } catch (PlanningCancellation.OptionalWorkLimit timeout) {
                System.out.printf("%s,%s,%d,%d,TIMEOUT,0,%.3f,false,0,-,-,-%n", config.get("dataset").getAsString(),
                        request.stock(), query.target() + 1, query.amount(), (System.nanoTime() - start) / 1e6);
            }
        }
    }
}
