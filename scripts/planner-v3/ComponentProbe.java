package com.moakiee.thunderbolt.core.crafting.planner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.regex.Pattern;

/** Offline component screen. Each method sees the same original stock, never another method's answer. */
public final class ComponentProbe {
    enum Method { DAG, MIX, RING, COVER, JOINT, PRICED, FIXED, RANKED }

    private static CraftPlan<Integer> solve(Method method, CraftGraph<Integer> graph, int target, long amount,
            PrimaryInputIndex.EntryScan<Integer> scan) {
        return switch (method) {
            case FIXED, RANKED -> {
                var session = new CraftPlannerV2.PlanningSession<Integer>();
                session.refineMissing = session.optimizeFeasible = false;
                int work = session.reachableWork(graph, target);
                if (work > CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK) yield null;
                int fallback = CraftPlannerV2.fallbackWorkBudget(work);
                session.bind(graph, target, 1_000_000, fallback, fallback);
                var order = method == Method.FIXED ? CraftPlannerV2.AllocationOrder.DEFAULT
                        : CraftPlannerV2.AllocationOrder.STOCK_FIRST;
                yield CraftPlannerV2.allocateFixed(session, amount, 1_000_000, order).plan();
            }
            case DAG -> scan.deterministicOrdinaryDag() == null ? null
                    : OrdinaryDagPlanner.tryPlan(graph, target, amount, scan.deterministicOrdinaryDag());
            case MIX -> {
                var search = V3MaterialSearch.compile(graph, target);
                yield search == null ? null : search.solve(amount, new CraftPlannerV3.Budget(1_000_000)).plan();
            }
            case RING -> {
                var assembly = ConservativeRingSearch.candidateAssembly(graph, scan.index(), target, amount);
                yield assembly == null ? null : ConservativeRingSearch.tryPlan(graph, scan.index(), assembly,
                        amount, new CraftPlannerV2.SharedCounterBudget(1_000_000)::tryConsume);
            }
            case COVER -> !JointProductExactCoverRecovery.hasBoundedFootprint(graph, target, amount) ? null
                    : JointProductExactCoverRecovery.tryPlan(graph, target, amount,
                            new CraftPlannerV2.SharedCounterBudget(1_000_000)::tryConsume);
            case JOINT -> V3RoutePolicy.tryPlan(graph, target, amount, new CraftPlannerV3.Budget(1_000_000));
            case PRICED -> {
                var index = new FeasibleConsumptionOptimizer.IndexCache<Integer>(true);
                index.shareEntryIndex(scan.index());
                index.expectSize(graph, target, scan.distances().size(), scan.patternCount(), scan.inputCount(), 0);
                var result = FeasibleConsumptionOptimizer.primaryPlan(graph, target, amount, index,
                        new CraftPlannerV2.SharedCounterBudget(1_000_000)::tryConsume);
                yield result == null ? null : result.plan();
            }
        };
    }

    public static void main(String[] args) throws Exception {
        System.out.println("request,work,method,status,ms,cost");
        var filter = Pattern.compile(System.getProperty("bench.methods", ".*"));
        for (var file : args) {
            var cfg = AwrBench.JSON.fromJson(Files.readString(Path.of(file)), com.google.gson.JsonObject.class);
            var input = AwrBench.readGraph(Path.of(cfg.get("input_path").getAsString()));
            var queries = AwrBench.readQueries(Path.of(cfg.get("targets_path").getAsString()), input.nItems());
            var graphs = new HashMap<String, CraftGraph<Integer>>();
            for (var entry : cfg.getAsJsonObject("stock_paths").entrySet()) {
                var stock = AwrBench.readStock(Path.of(entry.getValue().getAsString()), input.nItems());
                var builder = CraftGraph.<Integer>builder();
                input.recipes().forEach(builder::pattern);
                stock.forEach(builder::stock);
                graphs.put(entry.getKey(), builder.build());
            }
            for (var r : AwrBench.selectRequests(cfg, queries)) {
                var graph = graphs.get(r.stock());
                int target = r.query().target();
                long amount = switch (cfg.get("target_stock_policy").getAsString()) {
                    case "additional" -> Math.addExact(r.query().amount(), graph.stock(target));
                    case "available" -> r.query().amount();
                    default -> throw new IllegalArgumentException("unknown stock policy");
                };
                var scan = PrimaryInputIndex.scanReachable(graph, target, 8_000_000);
                var key = cfg.get("dataset").getAsString() + "/" + r.stock() + "/" + (target + 1) + "/" + r.query().amount();
                for (var method : Method.values()) {
                    if (!filter.matcher(method.name()).matches()) continue;
                    CraftPlan<Integer> answer = null;
                    long start = System.nanoTime();
                    String status = "none";
                    try (var ignored = PlanningCancellation.limitOptionalWork(500_000_000L)) {
                        answer = solve(method, graph, target, amount, scan);
                    } catch (PlanningCancellation.OptionalWorkLimit stop) {
                        status = "cutoff";
                    }
                    double ms = (System.nanoTime() - start) / 1e6;
                    if (answer != null && answer.feasible()) {
                        status = AwrBench.replay(input, AwrBench.physicalFirings(answer), answer.usedStock(), target, amount);
                        if (!"pass".equals(status) || !answer.supported() || !answer.missing().isEmpty()
                                || answer.usedStock().entrySet().stream().anyMatch(e -> e.getValue() <= 0
                                        || e.getValue() > graph.stock(e.getKey())))
                            throw new AssertionError(key + " " + method + " " + status);
                    }
                    System.out.printf(Locale.ROOT, "%s,%d,%s,%s,%.4f,%s%n", key, scan.work(), method, status, ms,
                            "pass".equals(status) ? answer.executionCount() : "");
                }
            }
        }
    }
}
