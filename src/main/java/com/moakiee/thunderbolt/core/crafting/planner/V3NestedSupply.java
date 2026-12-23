package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Isolate a feedback component inside a larger assembly. Partial witnesses
 * reserve their actual stock. Only a new replay of the combined firings can
 * certify the original order.
 */
record V3NestedSupply<K>(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget completion) {
    static <K> CraftPlan<K> repair(CraftGraph<K> graph, K target, long amount, V3SparseSupply.Conflict<K> conflict,
            CraftPlannerV3.Budget budget) {
        PlanningCancellation.check();
        if (!V3LargeFrontier.admits(graph, target, amount) || !target.equals(conflict.product().output())) return null;
        return new V3NestedSupply<>(graph, target, amount, budget).nested(conflict);
    }

    private static <K> CraftPlan<K> repairBranch(CraftGraph<K> graph, CraftPattern<K> product, long amount,
            Map<K, Long> bill, Set<K> cycle, CraftPlannerV3.Budget budget) {
        K target = product.output();
        long batches = Sat.ceilDiv(amount - graph.ordinaryStock(target), product.outputAmount());
        for (var branch : bill.entrySet()) {
            PlanningCancellation.check();
            K key = branch.getKey();
            if (!cycle.contains(key)) continue;
            long need = Sat.mul(batches, branch.getValue());
            if (need >= Sat.SAT || need <= graph.ordinaryStock(key)) continue;
            var suppliers = graph.patternsFor(key);
            if (suppliers.size() != 1 || suppliers.getFirst().byproducts().isEmpty()) {
                var plan = V3JoinedSupply.repair(graph, target, amount, key, product, budget);
                if (plan != null || budget.refused) return plan;
                continue;
            }

            // Reserve the loop's actual draws. Quote all other inputs in one
            // balance, so siblings may share a batch but never spend it twice.
            var branchPlan = V3JoinedSupply.repair(graph, key, need, key, null, budget.slice(budget.remaining() / 2));
            if (branchPlan == null) continue;
            if (!budget.spend(branchPlan.usedStock().size() + branchPlan.firings().size()
                    + product.inputs().size())) return null;
            var counts = new LinkedHashMap<>(branchPlan.firings());
            var inputs = product.inputs().stream().filter(in -> !key.equals(in.key())).toList();
            var remainder = new CraftPattern<>(target, product.outputAmount(), inputs, product.source());
            var residual = graph.withoutStock(branchPlan.usedStock()).withSinglePatternOverride(
                    target, List.of(remainder), graph.hasByproducts(), false, graph.hasTagConversions());
            var rest = V3SupplyProjection.solve(residual, target, amount, budget, V3SupplyProjection.Scope.LOCAL);
            if (budget.refused) return null;
            if (rest == null || rest.firings().getOrDefault(remainder, 0L) != batches) continue;
            if (!budget.spend(rest.firings().size())) return null;
            rest.firings().forEach((p, n) -> counts.merge(p == remainder ? product : p, n, Sat::add));
            var complete = MaterialDagReplay.tryFeedbackPlan(graph, counts, target, amount, budget);
            if (complete != null || budget.refused) return complete;
        }
        return null;
    }

    // Collapse a deterministic finishing chain. An assembly can have just
    // one hard input after independently paying its other branches. Quote
    // that intermediate against the remaining stock, then recertify the
    // entire vector: neither the bill nor dispatch safety is compositional.
    CraftPlan<K> nested(V3SparseSupply.Conflict<K> conflict) {
        var finish = new LinkedHashMap<CraftPattern<K>, Long>();
        var reserved = new HashMap<K, Long>();
        var excluded = new HashSet<K>();
        K key = target;
        long need = amount;
        while (excluded.add(key) && finish.size() < V3ResidualProof.MAX_RECIPES) {
            PlanningCancellation.check();
            long stock = graph.ordinaryStock(key);
            if (need <= stock || need >= Sat.SAT) return null;
            long deficit = need - stock;
            // A sparse conflict identifies a particular finishing route even
            // when there are other ways to make the requested item.
            var routes = conflict != null && finish.isEmpty() ? List.of(conflict.product()) : graph.patternsFor(key);
            if (routes.size() == 1 && !routes.getFirst().byproducts().isEmpty()) return null;
            if (routes.size() == 1 && V3StockPurchase.unary(routes.getFirst())) {
                if (!completion.spend()) return null;
                var p = routes.getFirst();
                long batches = Sat.ceilDiv(deficit, p.outputAmount());
                if (stock > 0) reserved.put(key, stock);
                finish.put(p, batches);
                var input = p.inputs().getFirst();
                need = Sat.mul(batches, input.amount());
                key = input.key();
                continue;
            }
            if (stock > 0 && conflict == null) reserved.put(key, stock);
            var residual = conflict == null || reserved.isEmpty() ? graph : graph.withoutStock(reserved);
            for (var p : routes) {
                PlanningCancellation.check();
                if (!completion.spend()) return null;
                if (p.inputs().size() < 2 || !p.byproducts().isEmpty()
                        || V3ResidualProof.slots(p) > V3ResidualProof.MAX_SLOTS) continue;
                if (!completion.spend(p.inputs().size())) return null;
                if (!V3StockSupport.ordinary(p)) continue;
                var bill = V3BatchPresolve.bill(p);
                if (bill.size() < 2) continue;
                if (conflict != null) {
                    var branch = repairBranch(residual, p, need, bill, conflict.cycle(), completion);
                    if (branch != null) return finish.isEmpty() ? branch : combine(finish, branch);
                    if (completion.refused) return null;
                    continue;
                }
                var plan = reduce(p, Sat.ceilDiv(deficit, p.outputAmount()), bill, finish, reserved, excluded);
                if (plan != null || completion.refused) return plan;
            }
            break;
        }
        return null;
    }

    private CraftPlan<K> reduce(CraftPattern<K> product, long batches, Map<K, Long> bill,
            Map<CraftPattern<K>, Long> finish, Map<K, Long> reserved, Set<K> excluded) {
        K part = null;
        long need = 0;
        boolean branch = false;
        for (var e : bill.entrySet()) {
            K key = e.getKey();
            if (excluded.contains(key)) return null;
            long units = Sat.mul(batches, e.getValue());
            if (units >= Sat.SAT) return null;
            if (units <= graph.ordinaryStock(key)) continue;
            var routes = graph.patternsFor(key);
            if (routes.size() == 1 && V3StockPurchase.unary(routes.getFirst())) branch = true;
            else {
                if (part != null || routes.isEmpty()) return null;
                part = key;
                need = units;
            }
        }
        if (part == null || !branch || !completion.spend(reserved.size() + finish.size() + bill.size())) return null;
        var draws = new HashMap<>(reserved);
        var counts = new LinkedHashMap<>(finish);
        counts.put(product, batches);
        var avoid = new HashSet<>(excluded);
        avoid.add(part);
        for (var e : bill.entrySet()) {
            K key = e.getKey();
            if (key.equals(part)) continue;
            long total = Sat.mul(batches, e.getValue());
            long paid = Math.min(total, graph.ordinaryStock(key) - draws.getOrDefault(key, 0L));
            if (paid > 0) draws.merge(key, paid, Sat::add);
            if (paid == total) continue;
            var purchase = V3StockPurchase.find(graph, key, total - paid, avoid,
                    k -> graph.ordinaryStock(k) - draws.getOrDefault(k, 0L), Sat.SAT, completion);
            if (purchase == null) return null;
            for (var v = purchase; v.parent() != null; v = v.parent()) {
                if (!completion.spend()) return null;
                counts.merge(v.recipe(), v.batches(), Sat::add);
                long quantity = Sat.mul(v.batches(), v.recipe().inputs().getFirst().amount());
                long withdrawn = quantity - Math.max(0, v.amount());
                if (withdrawn > 0) draws.merge(v.key(), withdrawn, Sat::add);
            }
        }
        if (counts.size() >= V3ResidualProof.MAX_RECIPES) return null;
        var residual = draws.isEmpty() ? graph : graph.withoutStock(draws);
        // Reopen a nested assembly only for two independently missing arms.
        // A stocked input is a boundary of the return projection.
        if (!hasFork(residual, part)) return null;
        var subplan = V3JoinedSupply.assembly(residual, part, need, completion);
        return subplan == null ? null : combine(counts, subplan);
    }

    private CraftPlan<K> combine(Map<CraftPattern<K>, Long> counts, CraftPlan<K> subplan) {
        if (!completion.spend(subplan.firings().size())) return null;
        subplan.firings().forEach((p, n) -> counts.merge(p, n, Sat::add));
        return MaterialDagReplay.tryFeedbackPlan(graph, counts, target, amount, completion);
    }

    private boolean hasFork(CraftGraph<K> residual, K part) {
        for (var p : residual.patternsFor(part)) {
            if (!completion.spend()) return false;
            if (p.inputs().size() < 2 || p.inputs().size() >= V3ResidualProof.MAX_SLOTS
                    || !V3StockSupport.ordinary(p)) continue;
            if (!completion.spend(p.inputs().size())) return false;
            K first = null;
            for (var in : p.inputs()) {
                if (residual.ordinaryStock(in.key()) > 0) continue;
                if (first == null) first = in.key();
                else if (!first.equals(in.key())) return true;
            }
        }
        return false;
    }
}
