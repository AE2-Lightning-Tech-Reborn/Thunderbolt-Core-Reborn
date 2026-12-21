package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Search for an exchange of external inputs for a scarce intermediate. Cut at
 * the intermediate, expand its bill backwards, and meet the bill with a joint
 * producer reachable from the cut. A bidirectional search avoids enumerating
 * combinations of complete orders. Only exact stock, SCC and dispatch checks
 * can admit a proposal.
 */
final class V3SupplyExchange<K> {
    private final V3SupplyColumns<K> model;
    private final CraftPlannerV3.Budget budget;
    private final K resource;
    private final Map<K, List<CraftPattern<K>>> producers = new HashMap<>();
    private final Map<K, List<CraftPattern<K>>> consumers = new HashMap<>();
    private final Map<K, CraftPattern<K>> payments = new HashMap<>();
    private final Map<K, CraftPattern<K>> parent = new HashMap<>();

    static <K> CraftPlan<K> tryPlan(V3SupplyColumns<K> model, long amount, CraftPlannerV3.Budget budget) {
        if (!budget.spend(model.rows + model.columns.size() / 4)) return null;
        int[] supply = new int[model.rows], demand = new int[model.rows];
        for (var c : model.columns) {
            for (int i = 0; i < c.rows.length; i++) {
                if (c.values[i] > 0) supply[c.rows[i]]++;
                else demand[c.rows[i]]++;
            }
        }
        int cut = -1;
        long best = 0;
        // Eliminating this balance separates the most supplier/consumer pairs.
        for (int i = 1; i < model.rows; i++) {
            long pairs = (long) supply[i] * demand[i];
            if (pairs > best) {
                best = pairs;
                cut = i;
            }
        }
        if (cut < 0) return null;
        var key = model.index.keys.get(model.keys[cut]);
        return new V3SupplyExchange<>(model, key, budget).search(amount);
    }

    private V3SupplyExchange(V3SupplyColumns<K> model, K resource, CraftPlannerV3.Budget budget) {
        this.model = model;
        this.resource = resource;
        this.budget = budget;
        for (var c : model.columns) {
            PlanningCancellation.check();
            if (c.seed >= 0) continue;
            index(c.route);
            for (var alias : c.aliases) index(alias);
        }
    }

    private long batch(CraftPattern<K> p) {
        long total = 0;
        for (var slot : p.inputs()) total = Sat.add(total, slot.amount());
        return total;
    }

    private void index(CraftPattern<K> p) {
        producers.computeIfAbsent(p.output(), ignored -> new ArrayList<>()).add(p);
        if (p.inputs().size() == 1)
            consumers.computeIfAbsent(p.inputs().getFirst().key(), ignored -> new ArrayList<>()).add(p);
    }

    private record State<K>(K key, List<CraftPattern<K>> chain, CraftPattern<K> payment) {}

    private CraftPlan<K> search(long amount) {
        // Apart from its usual independent source, an ingredient has to admit
        // a real purchase from the cut resource to be part of this component.
        var queue = new ArrayDeque<State<K>>();
        var seen = new HashSet<K>();
        queue.add(new State<>(resource, List.of(), null));
        seen.add(resource);
        while (!queue.isEmpty()) {
            PlanningCancellation.check();
            var state = queue.remove();
            var alternatives = producers.get(state.key);
            if (alternatives == null) continue;
            // Start with the smallest real batch. Two equal-rate conversions can
            // need very different quantities in hand before the first refund.
            alternatives.sort(Comparator.comparingLong(this::batch));
            for (var p : alternatives) {
                if (!budget.spend(1 + p.inputs().size())) return null;
                var bill = new LinkedHashMap<K, Long>();
                var payment = state.payment;
                for (var in : p.inputs()) {
                    int id = model.index.keyId(in.key());
                    if (model.source[id] < 0) bill.merge(in.key(), in.amount(), Sat::add);
                    else if (payment == null) payment = payment(in.key());
                }
                if (budget.refused) return null;
                if (bill.isEmpty() || bill.containsKey(resource) || state.chain.size() >= V3ResidualProof.MAX_RECIPES) continue;
                var chain = new ArrayList<>(state.chain);
                chain.add(p);
                if (bill.size() == 1) {
                    K next = bill.keySet().iterator().next();
                    if (seen.add(next)) {
                        var step = new State<>(next, chain, payment);
                        if (payment == null) queue.addLast(step);
                        else queue.addFirst(step);
                    }
                } else if (payment != null) {
                    var order = new V3ExchangeOrder<>(model, budget, resource, bill.keySet());
                    if (!order.prepare(amount)) {
                        if (budget.refused) return null;
                        continue;
                    }
                    if (!forward()) return null;
                    long charge = Sat.mul(order.paymentCount(payment), payment.inputs().getFirst().amount());
                    var basis = meet(chain, bill, order.quantum, charge);
                    if (budget.refused) return null;
                    if (basis == null) continue;
                    return order.finish(amount, basis, payment);
                }
            }
        }
        return null;
    }

    private CraftPattern<K> payment(K key) {
        if (payments.containsKey(key)) return payments.get(key);
        var options = model.graph.patternsFor(key);
        if (!budget.spend(options.size())) return null;
        CraftPattern<K> best = null;
        for (var p : options) {
            if (p.inputs().size() != 1 || !p.inputs().getFirst().key().equals(resource)
                    || !V3StockSupport.ordinary(p)) continue;
            if (best == null || p.inputs().getFirst().amount() < best.inputs().getFirst().amount()) best = p;
        }
        payments.put(key, best);
        return best;
    }

    // Cheapest in number of steps. The reverse search explores alternate rates.
    private boolean forward() {
        var queue = new ArrayList<K>();
        queue.add(resource);
        for (int i = 0; i < queue.size(); i++) {
            if ((i & 127) == 0) PlanningCancellation.check();
            var routes = consumers.getOrDefault(queue.get(i), List.of());
            if (!budget.spend(1 + routes.size() / 8)) return false;
            for (var p : routes) {
                if (p.output().equals(resource)) continue;
                var previous = parent.putIfAbsent(p.output(), p);
                if (previous == null) queue.add(p.output());
                else if (previous.inputs().getFirst().key().equals(queue.get(i)) && batch(p) < batch(previous))
                    parent.put(p.output(), p);
            }
        }
        return true;
    }

    // Track both the marginal input rate and the whole-batch startup bill.
    private record Path<K>(K root, K key, Path<K> previous, CraftPattern<K> step, double need, long startup) {
        boolean contains(K k) {
            for (var path = this; path != null; path = path.previous) if (path.key.equals(k)) return true;
            return false;
        }
    }

    private Basis<K> meet(List<CraftPattern<K>> chain, Map<K, Long> bill, long quantum, long charge) {
        var queue = new ArrayList<Path<K>>();
        var paths = new HashMap<K, List<Path<K>>>();
        bill.forEach((key, units) -> queue.add(new Path<>(key, key, null, null, units, units)));
        var candidates = new ArrayList<CraftPattern<K>>();
        for (var col : model.columns) {
            PlanningCancellation.check();
            var p = col.route;
            if (p.inputs().size() != 1 || p.byproducts().size() + 1 < bill.size()) continue;
            var key = p.inputs().getFirst().key();
            if (!key.equals(resource) && !parent.containsKey(key)) continue;
            candidates.add(p);
            candidates.addAll(col.aliases);
        }
        Basis<K> best = null;
        for (int first = 0; first < queue.size(); ) {
            int end = queue.size();
            for (int i = first; i < end; i++) {
                var path = queue.get(i);
                paths.computeIfAbsent(path.key, ignored -> new ArrayList<>()).add(path);
            }
            if (!budget.spend(1 + candidates.size() / 8)) return null;
            for (var p : candidates) {
                var offers = paths.get(p.output());
                if (offers == null || !covers(p, paths, bill.size())) continue;
                for (var offer : offers) {
                    if (!budget.spend()) return null;
                    var candidate = combine(p, offer, paths, chain, bill.size());
                    if (budget.refused) return null;
                    if (candidate != null && (best == null || candidate.better(best, quantum))) best = candidate;
                }
            }
            if (best != null && best.spacing(quantum) >= Sat.add(charge, best.reserve())) return best;
            for (int i = first; i < end; i++) {
                if ((i & 127) == 0) PlanningCancellation.check();
                var path = queue.get(i);
                var options = producers.getOrDefault(path.key, List.of());
                if (!budget.spend(1 + options.size() / 8)) return null;
                for (var p : options) {
                    if (p.inputs().size() != 1 || !p.byproducts().isEmpty()) continue;
                    var in = p.inputs().getFirst();
                    K key = in.key();
                    if (key.equals(resource) || bill.containsKey(key) || path.contains(key)) continue;
                    if (queue.size() >= V3SupplyColumns.MAX_COLUMNS) return best;
                    long startup = Sat.mul(Sat.ceilDiv(path.startup, p.outputAmount()), in.amount());
                    double rate = path.need * in.amount() / p.outputAmount();
                    if (startup < Sat.SAT && Double.isFinite(rate))
                        queue.add(new Path<>(path.root, key, path, p, rate, startup));
                }
            }
            first = end;
        }
        return best;
    }

    private boolean covers(CraftPattern<K> p, Map<K, List<Path<K>>> paths, int n) {
        int connected = 1;
        for (var side : p.byproducts()) if (paths.containsKey(side.key())) connected++;
        return connected >= n;
    }

    private Basis<K> combine(CraftPattern<K> p, Path<K> main, Map<K, List<Path<K>>> paths,
            List<CraftPattern<K>> chain, int n) {
        double scale = main.need / p.outputAmount();
        var chosen = new LinkedHashMap<K, Path<K>>();
        chosen.put(main.root, main);
        for (var side : p.byproducts()) {
            var options = paths.get(side.key());
            if (options == null) continue;
            if (!budget.spend(1 + options.size() / 4)) return null;
            for (var path : options) {
                if (path.root.equals(main.root) || path.need > scale * side.amount()) continue;
                var prev = chosen.get(path.root);
                if (prev == null || path.need < prev.need || path.need == prev.need && path.startup < prev.startup)
                    chosen.put(path.root, path);
            }
        }
        if (chosen.size() != n) return null;
        var used = new HashSet<K>();
        var sequence = new ArrayList<>(chain);
        for (var q : chain) used.add(q.output());
        for (var path : chosen.values()) {
            int at = sequence.size();
            for (var v = path; v != null; v = v.previous) {
                if (!used.add(v.key)) return null;
                if (v.step != null) sequence.add(at, v.step);
            }
        }
        sequence.add(p);
        K key = p.inputs().getFirst().key();
        while (!key.equals(resource)) {
            if (!used.add(key)) return null;
            var q = parent.get(key);
            sequence.add(q);
            key = q.inputs().getFirst().key();
        }
        if (sequence.size() > V3ResidualProof.MAX_RECIPES || !budget.spend(sequence.size())) return null;
        return Basis.reduce(sequence, resource);
    }

    /** Smallest integer multiple covering every conversion in a proposed bill. */
    record Basis<K>(Map<CraftPattern<K>, Long> counts, long input, long output, long cost, long reserve) {
        long gain() { return output - input; }
        long spacing(long quantum) { return V3BatchPresolve.gcd(gain(), quantum); }

        boolean better(Basis<K> other, long quantum) {
            if (spacing(quantum) != other.spacing(quantum)) return spacing(quantum) > other.spacing(quantum);
            return (double) cost / gain() < (double) other.cost / other.gain();
        }

        static <K> Basis<K> reduce(List<CraftPattern<K>> sequence, K key) {
            var counts = new LinkedHashMap<CraftPattern<K>, Long>();
            var demand = new HashMap<K, Long>();
            demand.put(key, 1L);
            long output = 1, cost = 0;
            for (var p : sequence) {
                long need = demand.getOrDefault(p.output(), 0L);
                if (need <= 0 || need >= Sat.SAT) return null;
                long divisor = V3BatchPresolve.gcd(need, p.outputAmount());
                long factor = p.outputAmount() / divisor;
                if (factor > 1) {
                    output = Sat.mul(output, factor);
                    if (output >= Sat.SAT) return null;
                    cost = Sat.mul(cost, factor);
                    demand.replaceAll((k, v) -> Sat.mul(v, factor));
                    counts.replaceAll((q, v) -> Sat.mul(v, factor));
                }
                long n = need / divisor;
                if (n <= 0 || counts.put(p, n) != null) return null;
                demand.remove(p.output());
                for (var in : p.inputs()) demand.merge(in.key(), Sat.mul(n, in.amount()), Sat::add);
                for (var side : p.byproducts()) {
                    long available = Sat.mul(n, side.amount());
                    if (available >= Sat.SAT || demand.getOrDefault(side.key(), 0L) > available) return null;
                    demand.remove(side.key());
                }
                cost = Sat.add(cost, Sat.mul(n, p.executionCost()));
            }
            long input = demand.getOrDefault(key, 0L);
            if (input <= 0 || input >= output || cost >= Sat.SAT) return null;
            return new Basis<>(counts, input, output, cost, sequence.getFirst().outputAmount());
        }
    }
}
