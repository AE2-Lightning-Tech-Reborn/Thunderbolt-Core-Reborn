package com.moakiee.thunderbolt.core.crafting.planner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.regex.Pattern;

/** Every method and work checkpoint sees the original inventory and a fresh search. */
public final class ComponentProbe {
    enum Method {
        DAG, MIX, ADAPTIVE, MATERIAL, PRIMARY, RETRY, CUTS, REVERSE, FRACTIONAL, DEMAND,
        RING, COVER, JOINT, PRICED, FIXED, RANKED, FRONTIER, SUPPLY, FRONTIER_SUPPLY, DEEP, WIDEN;
        boolean dictionary() { return ordinal() >= PRIMARY.ordinal() && ordinal() <= DEMAND.ordinal(); }
    }

    private static final class Unsupported extends RuntimeException {
        Unsupported() { super(null, null, false, false); }
    }

    private static CraftPlan<Integer> solve(Method method, CraftGraph<Integer> graph, int target, long amount,
            PrimaryInputIndex.EntryScan<Integer> scan, PrimaryInputIndex<Integer> index, CraftPlannerV3.Budget budget) {
        // The frontier operates on the original producers, even if the entire graph
        // did not fit the entry scan. A fresh supply index belongs to one attempt.
        if (method == Method.FRONTIER || method == Method.SUPPLY || method == Method.FRONTIER_SUPPLY
                || method == Method.DEEP || method == Method.WIDEN) {
            if (!V3LargeFrontier.admits(graph, target, amount)) throw new Unsupported();
            if (method == Method.DEEP) return V3DeepFrontier.tryPlan(graph, target, amount, budget);
            if (method == Method.WIDEN) return V3DeepFrontier.widen(graph, target, amount, budget);
            if (method == Method.FRONTIER) return V3LargeFrontier.tryPlan(graph, target, amount, budget);
            if (method == Method.FRONTIER_SUPPLY)
                return V3SupplyProjection.frontier(graph, target, amount, new V3SupplyProjection.Index<>(graph, target, budget));
            return V3SupplyProjection.recover(graph, target, amount, budget, V3SupplyProjection.Scope.LOCAL);
        }
        if (index == null) throw new Unsupported();
        if (method.dictionary()) {
            var search = V3MaterialSearch.compileAdmitted(graph, target, index);
            if (search != null) {
                if (!V3BulkMix.admitsOrdinary(index.keys.size(), scan.patternCount())) throw new Unsupported();
                var result = search.bulk(amount, budget);
                return result == null ? null : result.plan();
            }
            if (!graph.hasByproducts() || !V3BulkMix.admitsJoint(index)) throw new Unsupported();
            return V3BulkMix.tryJoint(graph, target, amount, index, budget);
        }
        return switch (method) {
            case FIXED, RANKED -> {
                var session = new CraftPlannerV2.PlanningSession<Integer>();
                session.refineMissing = session.optimizeFeasible = false;
                int work = session.reachableWork(graph, target);
                if (work > CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK) throw new Unsupported();
                int limit = budget.remaining(), fallback = CraftPlannerV2.fallbackWorkBudget(work);
                session.bind(graph, target, limit, fallback, fallback);
                var order = method == Method.FIXED ? CraftPlannerV2.AllocationOrder.DEFAULT
                        : CraftPlannerV2.AllocationOrder.STOCK_FIRST;
                var result = CraftPlannerV2.allocateFixed(session, amount, limit, order);
                int used = limit - session.searchWorkBudget.remaining;
                if (used > 0 && !budget.spend(used)) throw new AssertionError("fixed budget overrun");
                yield result.plan();
            }
            case DAG -> {
                if (scan.deterministicOrdinaryDag() == null) throw new Unsupported();
                yield budget.spend(scan.work())
                        ? OrdinaryDagPlanner.tryPlan(graph, target, amount, scan.deterministicOrdinaryDag()) : null;
            }
            case MIX, ADAPTIVE, MATERIAL -> {
                var search = V3MaterialSearch.compileAdmitted(graph, target, index);
                if (search == null) throw new Unsupported();
                yield search.solve(amount, budget).plan();
            }
            case RING -> {
                var assembly = ConservativeRingSearch.candidateAssembly(graph, index, target, amount);
                if (assembly == null) throw new Unsupported();
                yield ConservativeRingSearch.tryPlan(graph, index, assembly, amount, budget::spend);
            }
            case COVER -> {
                if (!JointProductExactCoverRecovery.hasBoundedFootprint(graph, target, amount)) throw new Unsupported();
                yield JointProductExactCoverRecovery.tryPlan(graph, target, amount, budget::spend);
            }
            case JOINT -> V3RoutePolicy.tryPlan(graph, target, amount, budget);
            case PRICED -> {
                var prices = new FeasibleConsumptionOptimizer.IndexCache<Integer>(true);
                prices.shareEntryIndex(index);
                prices.expectSize(graph, target, scan.distances().size(), scan.patternCount(), scan.inputCount(), 0);
                var result = FeasibleConsumptionOptimizer.primaryPlan(graph, target, amount, prices, budget::spend);
                yield result == null ? null : result.plan();
            }
            default -> throw new AssertionError(method);
        };
    }

    public static void main(String[] args) throws Exception {
        boolean features = Boolean.getBoolean("bench.entryFeatures");
        System.out.println("request,graph_id,dataset,graph_work,keys,patterns,inputs,sides,alternatives,stocked,amount,"
                + "budget,consumed_work,method,status,ms,allocated_bytes,cost,group,search_allocation,search_work,"
                + "first_vector_work,exhausted,incomplete,model_count,graph_group"
                + (features ? ",roots,slots,ready,funded,root_sides,root_alternatives,stock_fraction,batch_fraction" : ""));
        var filter = Pattern.compile(System.getProperty("bench.methods", "DAG|MIX|RING|COVER|JOINT|PRICED|FIXED|RANKED"));
        int[] budgets = Arrays.stream(System.getProperty("bench.budgets", "1000000").split(","))
                .mapToInt(Integer::parseInt).distinct().sorted().toArray();
        if (budgets.length == 0 || budgets[0] < 1) throw new IllegalArgumentException("positive budgets required");
        double seconds = Double.parseDouble(System.getProperty("bench.seconds", "0.5"));
        if (!Double.isFinite(seconds) || seconds <= 0 || seconds > 60) throw new IllegalArgumentException("invalid timeout");
        int limit = Integer.getInteger("bench.limit", Integer.MAX_VALUE), observed = 0;
        int scanLimit = Integer.getInteger("bench.scanWork", 8_000_000);
        if (scanLimit < 1 || scanLimit == Integer.MAX_VALUE) throw new IllegalArgumentException("invalid scan limit");
        for (var file : args) {
            var cfg = AwrBench.JSON.fromJson(Files.readString(Path.of(file)), com.google.gson.JsonObject.class);
            String dataset = cfg.get("dataset").getAsString();
            String anchors = cfg.has("output_anchors") ? cfg.get("output_anchors").getAsString() : "all";
            if (!anchors.equals("all") && !anchors.equals("first"))
                throw new IllegalArgumentException("invalid output_anchors");
            var input = AwrBench.readGraph(Path.of(cfg.get("input_path").getAsString()), anchors.equals("all"));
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
                if (observed++ == limit) return;
                var graph = graphs.get(r.stock());
                int target = r.query().target();
                long amount = switch (cfg.get("target_stock_policy").getAsString()) {
                    case "additional" -> Math.addExact(r.query().amount(), graph.stock(target));
                    case "available" -> r.query().amount();
                    default -> throw new IllegalArgumentException("unknown stock policy");
                };
                var scan = PrimaryInputIndex.scanReachable(graph, target, scanLimit);
                // Small graphs and deterministic DAGs pass admission without edge
                // tables. Only a rejected scan lacks distances as well as an index.
                var index = scan.index();
                if (index == null && scan.distances() != null)
                    index = PrimaryInputIndex.build(graph, target, scan.distances().size());
                var key = dataset + "/" + r.stock() + "/" + (target + 1) + "/" + r.query().amount();
                int alternatives = 0, stocked = 0;
                boolean tags = false;
                if (index != null) {
                    for (int i = 0; i < index.keys.size(); i++) {
                        if (index.patternStarts[i + 1] - index.patternStarts[i] > 1) alternatives++;
                        int item = index.keys.get(i);
                        if (graph.ordinaryStock(item) > 0) stocked++;
                        if (!tags && graph.hasTagConversions()) {
                            for (var route : graph.patternsFor(item)) {
                                if (route.executionCost() == 0) {
                                    tags = true;
                                    break;
                                }
                            }
                        }
                    }
                }
                String graphGroup = graphGroup(scan, tags, alternatives);
                String extra = features ? entryFeatures(graph, target, amount) : "";
                for (var method : Method.values()) {
                    if (!filter.matcher(method.name()).matches()) continue;
                    for (int allocation : budgets) {
                        var budget = new CraftPlannerV3.Budget(allocation);
                        var observations = new ArrayList<V3SolverStatistics.Observation>();
                        CraftPlan<Integer> answer = null;
                        String status = "none";
                        String adaptive = System.getProperty("thunderbolt.plannerV3.adaptiveScheduling");
                        String pass = System.getProperty("thunderbolt.plannerV3.dictionaryPass");
                        long bytes = AwrBench.allocatedBytes(), start = System.nanoTime();
                        try (var stats = V3SolverStatistics.observe(observations::add);
                                var deadline = PlanningCancellation.limitOptionalWork((long) (seconds * 1e9))) {
                            System.setProperty("thunderbolt.plannerV3.adaptiveScheduling", Boolean.toString(
                                    method == Method.ADAPTIVE || method == Method.MATERIAL || method.dictionary()));
                            System.setProperty("thunderbolt.plannerV3.dictionaryPass",
                                    method.dictionary() || method == Method.MATERIAL ? method.name() : "");
                            answer = solve(method, graph, target, amount, scan, index, budget);
                            if (budget.refused || answer != null && answer.budgetExhausted()) status = "cutoff";
                            else if (answer == null && budget.used == 0) status = "declined";
                        } catch (Unsupported unsupported) {
                            status = "unsupported";
                        } catch (PlanningCancellation.OptionalWorkLimit stop) {
                            status = "time_cutoff";
                        } finally {
                            restore("thunderbolt.plannerV3.adaptiveScheduling", adaptive);
                            restore("thunderbolt.plannerV3.dictionaryPass", pass);
                        }
                        double ms = (System.nanoTime() - start) / 1e6;
                        bytes = bytes < 0 ? -1 : AwrBench.allocatedBytes() - bytes;
                        if (answer != null && answer.feasible()) {
                            status = AwrBench.replay(input, AwrBench.physicalFirings(answer), answer.usedStock(), target, amount);
                            if (!"pass".equals(status) || !answer.supported() || !answer.missing().isEmpty()
                                    || !answer.usedReusableStock().isEmpty()
                                    || answer.firings().values().stream().anyMatch(n -> n <= 0)
                                    || answer.usedStock().entrySet().stream().anyMatch(e -> e.getValue() <= 0
                                            || e.getValue() > graph.stock(e.getKey())))
                                throw new AssertionError(key + " " + method + " " + status);
                        }
                        var active = observations.stream().filter(o -> o.work() > 0).toList();
                        var single = active.size() == 1 ? active.getFirst() : null;
                        if (budget.used > allocation) throw new AssertionError("budget overrun");
                        System.out.printf(Locale.ROOT, "%s,%s,%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%s,%s,%.4f,%d,%s,%s,%d,%d,%d,%s,%s,%d,%s%s%n",
                                csv(key), csv(dataset + "/" + (target + 1)), csv(dataset), scan.work(),
                                index == null ? 0 : index.keys.size(), scan.patternCount(), scan.inputCount(),
                                scan.byproductCount(), alternatives, stocked, amount, allocation, budget.used, method, status,
                                ms, bytes, "pass".equals(status) ? answer.executionCount() : "",
                                single == null ? "" : single.features().group(), single == null ? -1 : single.allocation(),
                                single == null ? -1 : single.work(), single == null ? -1 : single.firstVectorWork(),
                                single != null && single.exhausted(), single != null && single.incomplete(), active.size(),
                                csv(graphGroup), extra);
                    }
                }
            }
        }
    }

    // Available before starting any solver. Never include recipe handles,
    // the selected path, elapsed time or a result from another search.
    private static String entryFeatures(CraftGraph<Integer> graph, int target, long amount) {
        var routes = graph.patternsFor(target);
        long slots = 0, ready = 0, funded = 0, sides = 0, alternatives = 0;
        double coverage = 0;
        long additional = Math.max(1, amount - graph.ordinaryStock(target));
        for (var route : routes) {
            long count = Sat.ceilDiv(additional, route.outputAmount());
            sides += route.byproducts().size();
            boolean available = true;
            for (var input : route.inputs()) {
                long stock = graph.ordinaryStock(input.key());
                long bill = Sat.mul(count, input.amount());
                slots++;
                alternatives += graph.patternsFor(input.key()).size();
                if (stock >= bill) funded++;
                else available = false;
                coverage += Math.min(1.0, (double) stock / bill);
            }
            if (available) ready++;
        }
        return "," + routes.size() + "," + slots + "," + ready + "," + funded + "," + sides + "," + alternatives
                + "," + (double) graph.ordinaryStock(target) / amount + "," + coverage / Math.max(1, slots);
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }

    private static String graphGroup(PrimaryInputIndex.EntryScan<?> scan, boolean tags, int alternatives) {
        if (scan.distances() == null) return "unindexed";
        String kind = scan.hasStatefulInputs() ? "stateful"
                : tags ? "tag" : scan.byproductCount() > 0 ? "co-product" : "ordinary";
        int patterns = scan.patternCount();
        String size = patterns <= 16 ? "small" : patterns <= 64 ? "medium" : "large";
        String routes = alternatives == 0 ? "single-route"
                : alternatives <= 4 ? "few-alternative-items" : "many-alternative-items";
        return kind + "/" + size + "/" + routes;
    }

    private static String csv(String value) { return '"' + value.replace("\"", "\"\"") + '"'; }
}
