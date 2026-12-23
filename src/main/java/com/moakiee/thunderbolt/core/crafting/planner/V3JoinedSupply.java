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
    private final CraftPlannerV3.Budget budget, completion;
    private boolean mayNest;
    private List<CraftPattern<K>> alternatives = List.of();
    private final V3ReturnDemand.Pricing pricing;
    private V3ReturnMix<K> mix;
    private final Map<K, Boolean> refundReachable = new HashMap<>();

    static <K> CraftPlan<K> solve(CraftGraph<K> graph, K target, long amount,
            CraftPlannerV3.Budget budget) {
        return solve(graph, target, amount, budget, budget);
    }

    static <K> CraftPlan<K> solve(CraftGraph<K> graph, K target, long amount,
            CraftPlannerV3.Budget budget, CraftPlannerV3.Budget completion) {
        if (!V3LargeFrontier.admits(graph, target, amount) || graph.ordinaryStock(target) >= amount) return null;
        var search = new V3JoinedSupply<>(graph, target, amount, budget, completion);
        var plan = search.find(target, null);
        if (plan != null || budget.refused) return plan;
        plan = search.assembly();
        if (plan != null || completion.refused) return plan;
        return search.mayNest ? new V3NestedSupply<>(graph, target, amount, completion).nested(null) : null;
    }

    static <K> CraftPlan<K> repair(CraftGraph<K> graph, K target, long amount, K start,
            CraftPattern<K> product, CraftPlannerV3.Budget budget) {
        return new V3JoinedSupply<>(graph, target, amount, budget, budget, V3ReturnDemand.Pricing.LOT)
                .find(start, product);
    }

    static <K> CraftPlan<K> mixed(CraftGraph<K> graph, K target, long amount,
            V3ReturnMix<K> mix, CraftPlannerV3.Budget budget) {
        var search = new V3JoinedSupply<>(graph, target, amount, budget, budget, V3ReturnDemand.Pricing.MIXED);
        search.mix = mix;
        return search.find(mix.start(), mix.product());
    }

    // Trace a primary-input path back to the requested product through the
    // positive columns of the relaxation. Only this path is mandatory. Keep
    // the other supply choices available for paying for the complete lot.
    static <K> CraftPlan<K> returnTarget(CraftGraph<K> graph, K target, long amount,
            List<CraftPattern<K>> active, CraftPlannerV3.Budget budget) {
        var byOutput = new HashMap<K, List<CraftPattern<K>>>();
        for (var p : active) byOutput.computeIfAbsent(p.output(), k -> new ArrayList<>()).add(p);
        var queue = new ArrayDeque<K>();
        var parent = new HashMap<K, CraftPattern<K>>();
        queue.add(target);
        while (!queue.isEmpty()) {
            PlanningCancellation.check();
            K key = queue.remove();
            for (var p : byOutput.getOrDefault(key, List.of())) {
                if (!budget.spend(V3ResidualProof.slots(p))) return null;
                for (var in : p.inputs()) {
                    if (in.key().equals(target)) {
                        if (p.byproducts().isEmpty()) continue;
                        if (!budget.spend(parent.size())) return null;
                        var chain = new ArrayList<CraftPattern<K>>();
                        chain.add(p);
                        int slots = V3ResidualProof.slots(p);
                        for (var prev = parent.get(key); prev != null; prev = parent.get(prev.output())) {
                            chain.add(prev);
                            slots += V3ResidualProof.slots(prev);
                        }
                        if (slots > V3ResidualProof.MAX_SLOTS) continue;
                        Collections.reverse(chain.subList(1, chain.size()));
                        var search = new V3JoinedSupply<>(graph, target, amount, budget, budget);
                        search.alternatives = active;
                        return search.extend(chain, target, null, key, slots);
                    }
                    if (parent.putIfAbsent(in.key(), p) == null) queue.add(in.key());
                }
            }
        }
        return null;
    }

    static <K> CraftPlan<K> assembly(CraftGraph<K> graph, K part, long need, CraftPlannerV3.Budget budget) {
        return new V3JoinedSupply<>(graph, part, need, budget, budget).assembly();
    }

    private CraftPlan<K> assembly() {
        for (var product : graph.patternsFor(target)) {
            if (!admit(product, 0)) {
                if (budget.refused) return null;
                continue;
            }
            if (V3StockPurchase.unary(product) && graph.patternsFor(target).size() == 1) mayNest = true;
            if (product.inputs().size() < 2 || !V3StockSupport.ordinary(product)) continue;
            // Assembly feedback needs two distinct short inputs. Merge duplicate
            // slots before charging inventory, including stock of the final product.
            long batches = Sat.ceilDiv(amount - graph.ordinaryStock(target), product.outputAmount());
            if (!budget.spend(product.inputs().size())) return null;
            var bill = V3BatchPresolve.bill(product);
            if (!budget.spend(bill.size())) return null;
            int unstocked = 0;
            for (var it = bill.entrySet().iterator(); it.hasNext();) {
                var e = it.next();
                long stock = graph.ordinaryStock(e.getKey());
                if (Sat.mul(batches, e.getValue()) <= stock) it.remove();
                else {
                    if (stock == 0) unstocked++;
                    var suppliers = graph.patternsFor(e.getKey());
                    if (suppliers.size() == 1 && V3StockPurchase.unary(suppliers.getFirst())) mayNest = true;
                }
            }
            if (bill.size() < 2 || unstocked == 0) continue;

            // ReturnDemand stops at stocked inputs. The return must reach an
            // unstocked sibling outside the feedback component. This restriction
            // belongs to that projection alone, never to the full recipe graph.
            for (K key : bill.keySet()) {
                if (!budget.spend()) return null;
                if (unstocked == 1 && graph.ordinaryStock(key) == 0) continue;
                var plan = find(key, product);
                if (plan != null || budget.refused) return plan;
            }
        }
        return null;
    }

    private V3JoinedSupply(CraftGraph<K> graph, K target, long amount,
            CraftPlannerV3.Budget budget, CraftPlannerV3.Budget completion) {
        this(graph, target, amount, budget, completion, V3ReturnDemand.Pricing.PREFIX);
    }

    private V3JoinedSupply(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget,
            CraftPlannerV3.Budget completion, V3ReturnDemand.Pricing pricing) {
        this.pricing = pricing;
        this.graph = graph;
        this.target = target;
        this.amount = amount;
        this.budget = budget;
        this.completion = completion;
    }

    // Only mandatory recipes count against the path limit. The balance solver
    // can omit optional offers. Reject oversized routes before walking slots.
    private boolean admit(CraftPattern<K> p, int used) {
        PlanningCancellation.check();
        if (!budget.spend()) return false;
        int slots = V3ResidualProof.slots(p);
        return used + slots <= V3ResidualProof.MAX_SLOTS && (slots == 1 || budget.spend(slots - 1));
    }

    private record Step<K>(K key, List<CraftPattern<K>> path, CraftPattern<K> joint,
            Map<K, Double> refunds, int slots, double rate) {}

    private CraftPlan<K> find(K start, CraftPattern<K> assembly) {
        var queue = new ArrayDeque<Step<K>>();
        var seen = new HashSet<K>();
        // The finished assembly may not itself belong to the feedback component.
        if (assembly != null) seen.add(target);
        int reserved = assembly == null ? 0 : V3ResidualProof.slots(assembly);
        queue.add(new Step<>(start, List.of(), null, Map.of(), reserved, 1));
        seen.add(start);
        while (!queue.isEmpty()) {
            if (!budget.spend()) return null;
            var step = queue.remove();
            // At least one more recipe must close the path in extend().
            if (step.path.size() + 2 + (assembly == null ? 0 : 1) > V3ResidualProof.MAX_RECIPES) continue;
            for (var p : graph.patternsFor(step.key)) {
                if (!admit(p, step.slots)) {
                    if (budget.refused) return null;
                    continue;
                }
                int slots = step.slots + V3ResidualProof.slots(p);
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
                if (!budget.spend(step.path.size() + p.inputs().size())) return null;
                var refunds = step.refunds;
                if (joint == p && p.output().equals(start)) {
                    if (!budget.spend(p.byproducts().size())) return null;
                    refunds = new HashMap<>();
                    for (var side : p.byproducts()) refunds.merge(side.key(), (double) side.amount(), Double::sum);
                }
                var path = new ArrayList<>(step.path);
                path.add(p);
                for (var in : p.inputs()) {
                    double rate = step.rate * p.outputAmount() / in.amount();
                    double back = in.key().equals(start) ? rate : 0;
                    var refund = refunds.get(in.key());
                    if (refund != null) back += rate * refund / joint.outputAmount();
                    if (joint != null && back > 1) {
                        if (!budget.spend(path.size())) return null;
                        var support = new ArrayList<>(path);
                        Collections.rotate(support, -support.indexOf(joint));
                        var plan = extend(support, start, assembly, joint.output(), slots);
                        if (plan != null || budget.refused) return plan;
                    }
                    if (seen.add(in.key())) queue.add(new Step<>(in.key(), path, joint, refunds, slots, rate));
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
            if (!budget.spend()) return false;
            if (refundReachable.computeIfAbsent(side.key(), this::hasReturnConversion)) return true;
            if (budget.refused) return false;
        }
        return false;
    }

    private boolean hasReturnConversion(K key) {
        for (var p : graph.patternsFor(key)) {
            if (V3ReturnDemand.isReturnConversion(p, budget)) return true;
            if (budget.refused) return false;
        }
        return false;
    }

    private record Link<K>(K key, List<CraftPattern<K>> path, int slots, double fundedBatches) {}

    private CraftPlan<K> extend(List<CraftPattern<K>> support, K start, CraftPattern<K> assembly, K anchor, int slots) {
        int required = support.size() + (assembly == null ? 0 : 1);
        if (required >= V3ResidualProof.MAX_RECIPES || !budget.spend(slots)) return null;
        var states = new LinkedHashSet<K>();
        var outputs = new HashSet<K>();
        for (var p : support) {
            states.add(p.output());
            outputs.add(p.output());
            for (var side : p.byproducts()) outputs.add(side.key());
        }
        if (assembly != null) {
            var sides = support.getFirst().byproducts();
            if (!budget.spend(sides.size()) || sides.stream().allMatch(side -> states.contains(side.key()))) return null;
        }
        // For equally short paths prefer those with more batches available
        // immediately. This only orders the queue. Real inputs are shared.
        var queue = new PriorityQueue<>(Comparator.<Link<K>>comparingInt(v -> v.path.size())
                .thenComparingDouble(v -> -v.fundedBatches));
        var depth = new HashMap<K, Integer>();
        if (assembly != null) depth.put(target, 0);
        for (var p : support) for (var in : p.inputs()) {
            if (!outputs.contains(in.key()) && depth.putIfAbsent(in.key(), 0) == null)
                queue.add(new Link<>(in.key(), List.of(), slots, (double) graph.ordinaryStock(in.key()) / in.amount()));
        }
        while (!queue.isEmpty()) {
            if (!budget.spend()) return null;
            var link = queue.remove();
            if (link.path.size() + required >= V3ResidualProof.MAX_RECIPES) continue;
            for (var p : graph.patternsFor(link.key)) {
                if (!admit(p, link.slots)) {
                    if (budget.refused) return null;
                    continue;
                }
                if (p.inputs().isEmpty() || !p.byproducts().isEmpty() || !V3StockSupport.ordinary(p)) continue;
                int total = link.slots + V3ResidualProof.slots(p);
                for (var in : p.inputs()) {
                    if (!budget.spend()) return null;
                    if (anchor.equals(in.key())) {
                        if (!budget.spend(required + link.path.size())) return null;
                        var proposed = new ArrayList<>(support);
                        proposed.addAll(link.path);
                        proposed.add(p);
                        var plan = evaluate(proposed, start, assembly, proposed.get(support.size()).output(), total);
                        if (plan != null || budget.refused) return plan;
                        break;
                    }
                    if (states.contains(in.key())) continue;
                    int size = link.path.size() + 1;
                    if (depth.getOrDefault(in.key(), size) < size) continue;
                    if (!budget.spend(size)) return null;
                    var path = new ArrayList<>(link.path);
                    path.add(p);
                    depth.put(in.key(), size);
                    double batches = (double) graph.ordinaryStock(in.key()) / in.amount();
                    queue.add(new Link<>(in.key(), path, total, link.fundedBatches + batches));
                }
            }
        }
        return null;
    }

    private CraftPlan<K> evaluate(List<CraftPattern<K>> path, K start, CraftPattern<K> assembly, K anchor, int slots) {
        if (!budget.spend(slots + 2 * path.size() * path.size())) return null;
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
        if (!SmallConservativeSearch.conservative(new ArrayList<>(keys), core)) return extend(path, start, assembly, anchor, slots);
        var selected = new LinkedHashSet<>(path);
        List<CraftPattern<K>> dependent = List.of();
        if (!alternatives.isEmpty()) {
            dependent = new ArrayList<>();
            // A fractional purchase paid from this loop's side output can
            // starve startup. First fund it independently, then allow those
            // optional purchases if the independent projection fails.
            for (var p : alternatives) {
                if (!budget.spend(1 + p.inputs().size())) return null;
                boolean needsReturn = false;
                for (var in : p.inputs()) {
                    if (produced.contains(in.key()) && !states.contains(in.key())) {
                        needsReturn = true;
                        break;
                    }
                }
                if (needsReturn && !selected.contains(p)) dependent.add(p);
                else selected.add(p);
            }
        }
        if (!fund(path, states, produced, selected)) return null;
        if (assembly != null)
            return V3ReturnDemand.solve(graph, assembly, amount, path, selected, states, start, budget, completion, pricing, mix);
        var plan = V3CandidateBalance.joined(graph, new ArrayList<>(selected), path.size(),
                target, amount, List.of(), budget);
        if (plan == null && !budget.refused && !dependent.isEmpty() && selected.addAll(dependent)) {
            plan = V3CandidateBalance.joined(graph, new ArrayList<>(selected), path.size(),
                    target, amount, List.of(), budget);
        }
        if (plan == null || !alternatives.isEmpty() || selected.size() == core.size()) return plan;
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
            if (!budget.spend()) return plan;
            long n = plan.firings().getOrDefault(p, 0L);
            if (n == 0) continue;
            alternative.merge(p, n, Sat::add);
            if (core.contains(p) || p.executionCost() == 0 || !p.byproducts().isEmpty()) continue;
            if (!budget.spend(p.inputs().size())) return plan;
            var freed = V3BatchPresolve.bill(p);
            var paid = V3StockPurchase.find(graph, p.output(), Sat.mul(n, p.outputAmount()), states,
                    k -> graph.ordinaryStock(k) - Math.max(0L, plan.usedStock().getOrDefault(k, 0L)
                            - Sat.mul(n, freed.getOrDefault(k, 0L))), Sat.mul(n, p.executionCost()), budget);
            if (budget.refused) return plan;
            if (paid == null) continue;
            changed = true;
            // Another replacement may use this same recipe upstream.
            alternative.compute(p, (k, total) -> total == n ? null : total - n);
            for (var v = paid; v.parent() != null; v = v.parent()) {
                if (!budget.spend()) return plan;
                alternative.merge(v.recipe(), v.batches(), Sat::add);
            }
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
                if (!budget.spend()) return false;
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
            if (!budget.spend(1 + 2 * p.inputs().size())) return false;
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
                if (!budget.spend()) return false;
                K key = keys.get(i);
                outer: for (var p : graph.patternsFor(key)) {
                    if (!admit(p, 0)) {
                        if (budget.refused) return false;
                        continue;
                    }
                    if (!p.byproducts().isEmpty() || !V3StockSupport.ordinary(p)) continue;
                    for (var in : p.inputs()) {
                        if (!budget.spend()) return false;
                        if (states.contains(in.key()) || key.equals(in.key())) continue outer;
                    }
                    if (!budget.spend(1 + p.inputs().size())) return false;
                    choices.add(p);
                    for (var in : p.inputs()) if (seen.add(in.key())) keys.add(in.key());
                }
            }
            var next = new HashMap<K, Offer<K>>();
            for (var p : choices) {
                if (!budget.spend(1 + p.inputs().size())) return false;
                long cap = Sat.SAT;
                int size = 1;
                for (var in : p.inputs()) {
                    var child = offers.get(in.key());
                    long available = child == null ? graph.ordinaryStock(in.key()) : child.cap;
                    cap = Math.min(cap, available / in.amount());
                    if (child != null) size += child.recipes.size();
                }
                cap = Sat.mul(cap, p.outputAmount());
                var old = next.getOrDefault(p.output(), offers.get(p.output()));
                if (size > V3ResidualProof.MAX_RECIPES
                        || cap <= (old == null ? graph.ordinaryStock(p.output()) : old.cap)) continue;
                if (!budget.spend(size + p.inputs().size())) return false;
                var recipes = new ArrayList<CraftPattern<K>>(size);
                for (var in : p.inputs()) {
                    var child = offers.get(in.key());
                    if (child != null) recipes.addAll(child.recipes);
                }
                recipes.add(p);
                next.put(p.output(), new Offer<>(cap, recipes));
            }
            for (var e : next.entrySet()) {
                if (!budget.spend()) return false;
                offers.put(e.getKey(), e.getValue());
            }
            boolean ready = true;
            for (var e : required.entrySet()) {
                if (!budget.spend()) return false;
                if (produced.contains(e.getKey())) continue;
                var offer = offers.get(e.getKey());
                long available = offer == null ? graph.ordinaryStock(e.getKey()) : offer.cap;
                if (available < e.getValue()) ready = false;
            }
            if (ready && canStart(bills, offers)) {
                for (var key : required.keySet()) {
                    var offer = offers.get(key);
                    if (!budget.spend(offer == null ? 1 : 1 + offer.recipes.size())) return false;
                    if (offer != null) selected.addAll(offer.recipes);
                    if (selected.size() > V3ResidualProof.MAX_RECIPES) return false;
                }
                return true;
            }
            // The last new leaf may be several conversions away. Keep
            // propagating prices even once the expansion queue is empty.
            if (budget.refused || next.isEmpty() && last == keys.size()
                    || choices.size() > V3CandidateBalance.MAX_PATTERNS) return false;
            first = last;
        }
    }
}
