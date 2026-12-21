package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Search the bill of materials for useful feedback. A rate above one on a
 * projected path is only a reason to look for other inputs paying for it.
 * Attach paths from the outstanding inputs back to the selected component,
 * until that component has a positive conservation certificate.
 */
final class V3JoinedSupply<K> {
    private final CraftGraph<K> graph;
    private final K target;
    private final long amount;
    private final CraftPlannerV3.Budget budget;
    private final Map<K, Boolean> refundReachable = new HashMap<>();

    static <K> CraftPlan<K> solve(CraftGraph<K> graph, K target, long amount,
            CraftPlannerV3.Budget budget) {
        if (!V3LargeFrontier.admits(graph, target, amount) || graph.ordinaryStock(target) >= amount) return null;
        var search = new V3JoinedSupply<>(graph, target, amount, budget);
        var plan = search.find(target, null);
        if (plan != null || budget.refused) return plan;
        for (var product : graph.patternsFor(target)) {
            if (!search.charge(product)) return null;
            if (product.inputs().size() < 2 || !V3StockSupport.ordinary(product)) continue;
            // Assembly feedback needs two distinct short inputs. Merge duplicate
            // slots before charging inventory, including stock of the final product.
            long batches = Sat.ceilDiv(amount - graph.ordinaryStock(target), product.outputAmount());
            var bill = V3BatchPresolve.bill(product);
            bill.entrySet().removeIf(e -> Sat.mul(batches, e.getValue()) <= graph.ordinaryStock(e.getKey()));
            if (bill.size() < 2) continue;

            // ReturnDemand stops at stocked inputs. The return must reach an
            // unstocked sibling outside the feedback component. This restriction
            // belongs to that projection alone, never to the full recipe graph.
            int unstocked = 0;
            for (K key : bill.keySet()) if (graph.ordinaryStock(key) == 0) unstocked++;
            if (unstocked == 0) continue;
            for (K key : bill.keySet()) {
                if (unstocked == 1 && graph.ordinaryStock(key) == 0) continue;
                plan = search.find(key, product);
                if (plan != null || budget.refused) return plan;
            }
        }
        return null;
    }

    private V3JoinedSupply(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget) {
        this.graph = graph;
        this.target = target;
        this.amount = amount;
        this.budget = budget;
    }

    private boolean charge(CraftPattern<K> p) {
        PlanningCancellation.check();
        return !budget.refused && budget.spend(1 + p.inputs().size() + p.byproducts().size());
    }

    private record Step<K>(K key, List<CraftPattern<K>> path, CraftPattern<K> joint, double rate) {}

    private CraftPlan<K> find(K start, CraftPattern<K> assembly) {
        var queue = new ArrayDeque<Step<K>>();
        var seen = new HashSet<K>();
        // The finished assembly may not itself belong to the feedback component.
        if (assembly != null) seen.add(target);
        queue.add(new Step<>(start, List.of(), null, 1));
        seen.add(start);
        while (!queue.isEmpty()) {
            var step = queue.remove();
            for (var p : graph.patternsFor(step.key)) {
                if (!charge(p)) return null;
                var joint = step.joint;
                if (joint == null) {
                    if (!p.byproducts().isEmpty()) joint = p;
                    else if (assembly == null || p.inputs().size() != 1) continue;
                    if (joint != null && assembly != null && !hasRefundRoute(joint)) {
                        if (budget.refused) return null;
                        continue;
                    }
                } else if (!p.byproducts().isEmpty()) continue;
                if (p.inputs().isEmpty() || !V3StockSupport.ordinary(p)) continue;
                var path = new ArrayList<>(step.path);
                path.add(p);
                for (var in : p.inputs()) {
                    double rate = step.rate * p.outputAmount() / in.amount();
                    double back = in.key().equals(start) ? rate : 0;
                    if (joint != null && joint.output().equals(start)) {
                        for (var side : joint.byproducts()) if (side.key().equals(in.key()))
                            back += rate * side.amount() / joint.outputAmount();
                    }
                    if (joint != null && back > 1) {
                        var support = new ArrayList<>(path);
                        Collections.rotate(support, -support.indexOf(joint));
                        var plan = extend(support, start, assembly, joint.output());
                        if (plan != null || budget.refused) return plan;
                    }
                    if (path.size() < V3ResidualProof.MAX_RECIPES && seen.add(in.key()))
                        queue.add(new Step<>(in.key(), path, joint, rate));
                }
            }
        }
        return null;
    }

    // The assembly search ends in V3ReturnDemand. If none of the side
    // products has a return conversion, no extension of this path can work
    // in that model. This does not rule out a plan in the full graph.
    private boolean hasRefundRoute(CraftPattern<K> joint) {
        for (var side : joint.byproducts()) {
            if (refundReachable.computeIfAbsent(side.key(), this::hasReturnConversion)) return true;
            if (budget.refused) return false;
        }
        return false;
    }

    private boolean hasReturnConversion(K key) {
        for (var p : graph.patternsFor(key)) {
            PlanningCancellation.check();
            if (!budget.spend()) return false;
            if (V3ReturnDemand.isReturnConversion(p)) return true;
        }
        return false;
    }

    private record Link<K>(K key, List<CraftPattern<K>> path, double fundedBatches) {}

    private CraftPlan<K> extend(List<CraftPattern<K>> support, K start, CraftPattern<K> assembly, K anchor) {
        var states = new LinkedHashSet<K>();
        var outputs = new HashSet<K>();
        for (var p : support) {
            states.add(p.output());
            outputs.add(p.output());
            for (var side : p.byproducts()) outputs.add(side.key());
        }
        if (assembly != null && support.getFirst().byproducts().stream().allMatch(side -> states.contains(side.key())))
            return null;
        // For equally short paths prefer those with more batches available
        // immediately. This only orders the queue. Real inputs are shared.
        var queue = new PriorityQueue<>(Comparator.<Link<K>>comparingInt(v -> v.path.size())
                .thenComparingDouble(v -> -v.fundedBatches));
        var depth = new HashMap<K, Integer>();
        if (assembly != null) depth.put(target, 0);
        for (var p : support) for (var in : p.inputs()) {
            if (!outputs.contains(in.key()) && depth.putIfAbsent(in.key(), 0) == null)
                queue.add(new Link<>(in.key(), List.of(), (double) graph.ordinaryStock(in.key()) / in.amount()));
        }
        while (!queue.isEmpty()) {
            var link = queue.remove();
            if (link.path.size() + support.size() >= V3ResidualProof.MAX_RECIPES) continue;
            for (var p : graph.patternsFor(link.key)) {
                if (!charge(p)) return null;
                if (p.inputs().isEmpty() || !p.byproducts().isEmpty() || !V3StockSupport.ordinary(p)) continue;
                for (var in : p.inputs()) {
                    if (anchor.equals(in.key())) {
                        var proposed = new ArrayList<>(support);
                        proposed.addAll(link.path);
                        proposed.add(p);
                        var plan = evaluate(proposed, start, assembly, proposed.get(support.size()).output());
                        if (plan != null || budget.refused) return plan;
                        break;
                    }
                    if (states.contains(in.key())) continue;
                    int size = link.path.size() + 1;
                    if (depth.getOrDefault(in.key(), size) < size) continue;
                    var path = new ArrayList<>(link.path);
                    path.add(p);
                    depth.put(in.key(), size);
                    double batches = (double) graph.ordinaryStock(in.key()) / in.amount();
                    queue.add(new Link<>(in.key(), path, link.fundedBatches + batches));
                }
            }
        }
        return null;
    }

    private CraftPlan<K> evaluate(List<CraftPattern<K>> path, K start, CraftPattern<K> assembly, K anchor) {
        if (!budget.spend(2 * path.size() * path.size())) return null;
        var core = new LinkedHashMap<CraftPattern<K>, Long>();
        var states = new HashSet<K>();
        var keys = new LinkedHashSet<K>();
        var produced = new HashSet<K>();
        for (var p : path) {
            if (!states.add(p.output())) return null;
            core.put(p, 1L);
            produced.add(p.output());
            keys.add(p.output());
            for (var side : p.byproducts()) {
                produced.add(side.key());
                keys.add(side.key());
            }
            for (var in : p.inputs()) keys.add(in.key());
        }
        if (!SmallConservativeSearch.conservative(new ArrayList<>(keys), core)) return extend(path, start, assembly, anchor);
        var selected = new LinkedHashSet<>(path);
        if (!fund(path, states, produced, selected)) return null;
        if (assembly != null)
            return V3ReturnDemand.solve(graph, assembly, amount, path, selected, states, start, budget);
        var plan = V3CandidateBalance.joined(graph, new ArrayList<>(selected), path.size(),
                target, amount, List.of(), budget);
        if (plan == null || selected.size() == core.size()) return plan;
        return improve(plan, selected, core.keySet(), states);
    }

    // The first payment quotes only establish startup. Now the actual
    // quantities are known, compare whole-lot alternatives for the external
    // purchases. Keep the verified support if repricing or replay fails.
    private CraftPlan<K> improve(CraftPlan<K> plan, Set<CraftPattern<K>> selected,
            Set<CraftPattern<K>> core, Set<K> states) {
        var alternative = new LinkedHashMap<CraftPattern<K>, Long>();
        boolean changed = false;
        for (var p : selected) {
            long n = plan.firings().getOrDefault(p, 0L);
            if (n == 0) continue;
            alternative.merge(p, n, Sat::add);
            if (core.contains(p) || p.executionCost() == 0 || !p.byproducts().isEmpty()) continue;
            var freed = V3BatchPresolve.bill(p);
            var paid = V3StockPurchase.find(graph, p.output(), Sat.mul(n, p.outputAmount()), states,
                    k -> graph.ordinaryStock(k) - Math.max(0L, plan.usedStock().getOrDefault(k, 0L)
                            - Sat.mul(n, freed.getOrDefault(k, 0L))), Sat.mul(n, p.executionCost()), budget);
            if (budget.refused) return plan;
            if (paid == null) continue;
            changed = true;
            // Another replacement may use this same recipe upstream.
            alternative.compute(p, (k, total) -> total == n ? null : total - n);
            for (var v = paid; v.parent() != null; v = v.parent())
                alternative.merge(v.recipe(), v.batches(), Sat::add);
        }
        if (!changed) return plan;
        var other = MaterialDagReplay.tryFeedbackPlan(graph, alternative, target, amount, budget);
        return other != null && new PlanImprovement<>(plan).improvedCost(other) != null ? other : plan;
    }

    private record Offer<K>(long cap, List<CraftPattern<K>> recipes) {}

    // A component can quote its own products, but cannot start if every
    // firing needs at least one of those not-yet-produced materials.
    private boolean canStart(List<Map<K, Long>> bills, Map<K, Offer<K>> offers) {
        outer: for (var bill : bills) {
            for (var slot : bill.entrySet()) {
                var offer = offers.get(slot.getKey());
                long available = offer == null ? graph.ordinaryStock(slot.getKey()) : offer.cap;
                if (available < slot.getValue()) continue outer;
            }
            return true;
        }
        return false;
    }

    // Project the independent inputs together, growing the search one layer
    // at a time. A quote uses only the preceding layer. Unrelated recipe order
    // cannot make an extra conversion available partway through a pass.
    private boolean fund(List<CraftPattern<K>> path, Set<K> states, Set<K> produced,
            LinkedHashSet<CraftPattern<K>> selected) {
        var required = new LinkedHashMap<K, Long>();
        var bills = new ArrayList<Map<K, Long>>();
        for (var p : path) {
            var bill = V3BatchPresolve.bill(p);
            bills.add(bill);
            for (var slot : bill.entrySet()) {
                if (!slot.getKey().equals(path.getFirst().output()))
                    required.merge(slot.getKey(), slot.getValue(), Math::max);
            }
        }
        var keys = new ArrayList<>(required.keySet());
        var seen = new HashSet<>(keys);
        var offers = new HashMap<K, Offer<K>>();
        var choices = new ArrayList<CraftPattern<K>>();
        int first = 0;
        while (true) {
            PlanningCancellation.check();
            int last = keys.size();
            for (int i = first; i < last; i++) {
                K key = keys.get(i);
                outer: for (var p : graph.patternsFor(key)) {
                    if (!charge(p)) return false;
                    if (!p.byproducts().isEmpty() || !V3StockSupport.ordinary(p)) continue;
                    for (var in : p.inputs())
                        if (states.contains(in.key()) || key.equals(in.key())) continue outer;
                    choices.add(p);
                    for (var in : p.inputs()) if (seen.add(in.key())) keys.add(in.key());
                }
            }
            if (!budget.spend(choices.size())) return false;
            var previous = new HashMap<>(offers);
            boolean changed = false;
            for (var p : choices) {
                long cap = Sat.SAT;
                int size = 1;
                for (var in : p.inputs()) {
                    var child = previous.get(in.key());
                    long available = child == null ? graph.ordinaryStock(in.key()) : child.cap;
                    cap = Math.min(cap, available / in.amount());
                    if (child != null) size += child.recipes.size();
                }
                cap = Sat.mul(cap, p.outputAmount());
                var old = offers.get(p.output());
                if (size > V3ResidualProof.MAX_RECIPES
                        || cap <= (old == null ? graph.ordinaryStock(p.output()) : old.cap)) continue;
                var recipes = new ArrayList<CraftPattern<K>>(size);
                for (var in : p.inputs()) {
                    var child = previous.get(in.key());
                    if (child != null) recipes.addAll(child.recipes);
                }
                recipes.add(p);
                offers.put(p.output(), new Offer<>(cap, recipes));
                changed = true;
            }
            boolean ready = true;
            for (var e : required.entrySet()) {
                if (produced.contains(e.getKey())) continue;
                var offer = offers.get(e.getKey());
                long available = offer == null ? graph.ordinaryStock(e.getKey()) : offer.cap;
                if (available < e.getValue()) ready = false;
            }
            if (ready && canStart(bills, offers)) {
                for (var key : required.keySet()) {
                    var offer = offers.get(key);
                    if (offer != null) selected.addAll(offer.recipes);
                }
                return true;
            }
            // The last new leaf may be several conversions away. Keep
            // propagating prices even once the expansion queue is empty.
            if (!changed && last == keys.size() || choices.size() > V3CandidateBalance.MAX_PATTERNS) return false;
            first = last;
        }
    }
}
