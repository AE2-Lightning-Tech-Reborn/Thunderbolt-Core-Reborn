package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * A fractional order split between finishing recipes. Reuse its independent
 * branches as optional columns while replacing the cyclic branch with a
 * funded loop. Only the reference demand uses the fractional split.
 */
record V3ReturnMix<K>(CraftPattern<K> product, K start, long batches, List<CraftPattern<K>> support) {
    boolean attach(K other, K source, Set<K> cut, Set<CraftPattern<K>> selected, CraftPlannerV3.Budget budget) {
        if (!budget.spend(support.size())) return false;
        var byOutput = new HashMap<K, List<CraftPattern<K>>>();
        for (var p : support) byOutput.computeIfAbsent(p.output(), k -> new ArrayList<>()).add(p);
        var queue = new ArrayDeque<K>();
        var seen = new HashSet<K>();
        var supplied = new HashSet<K>();
        queue.add(product.output());
        seen.add(product.output());
        int slots = 0;
        while (!queue.isEmpty()) {
            PlanningCancellation.check();
            for (var p : byOutput.getOrDefault(queue.remove(), List.of())) {
                slots += V3ResidualProof.slots(p);
                if (slots > V3ResidualProof.MAX_SLOTS || !budget.spend(V3ResidualProof.slots(p))) return false;
                selected.add(p);
                if (V3StockPurchase.unary(p)) supplied.add(p.output());
                for (var in : p.inputs()) {
                    K key = in.key();
                    if (!cut.contains(key) && !other.equals(key) && !source.equals(key) && seen.add(key))
                        queue.add(key);
                }
            }
        }
        // Do not price the other finishers' independent purchases again
        // when opening the sibling. Their actual draws are still shared.
        for (var p : byOutput.getOrDefault(product.output(), List.of())) {
            if (p == product) continue;
            if (!budget.spend(p.inputs().size())) return false;
            for (var in : p.inputs()) if (supplied.contains(in.key())) cut.add(in.key());
        }
        return selected.size() <= V3ResidualProof.MAX_RECIPES;
    }

    // Try the corner where a direct startup purchase exhausts its raw lot.
    // A failed corner is never an infeasibility certificate.
    V3BatchPresolve.Band<K> starter(CraftGraph<K> graph, Set<CraftPattern<K>> selected, Set<K> skip,
            CraftPlannerV3.Budget budget) {
        for (var p : selected) {
            if (!budget.spend()) return null;
            if (!p.output().equals(start) || !V3StockPurchase.unary(p)) continue;
            var in = p.inputs().getFirst();
            if (skip.contains(in.key())) continue;
            long count = graph.ordinaryStock(in.key()) / in.amount();
            if (count > 0 && count <= V3CandidateBalance.MAX_INPUT) return V3BatchPresolve.Band.batch(p, count);
        }
        return null;
    }
}
