package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Resolve shared bottlenecks on a wide graph. Remove replenishable inputs from the
 * numerical problem, cut cycles in the selected support, then round whole batches
 * from consumers back to suppliers. Failed rounding feeds the actual shortage back
 * into the same dictionary. Only exact replay of original recipes can succeed.
 */
final class V3SparseSupply<K> {
    static final long NUMERIC_LIMIT = V3CandidateBalance.MAX_INPUT;
    private final V3SupplyColumns<K> model;
    private final CraftPlannerV3.Budget budget;
    private final V3SparseDictionary dictionary;
    private final long amount;
    private final long[] net, limits, counts;
    private final int[] consumers, producers, next, column, pending, order, last;
    private final long[] yield;
    private final int[] selected, consumer, visited;
    private final int extra;
    private final int[] hits;
    enum Mode { ORDINARY, TRACE, PARTIAL, RETURN }
    private final Mode mode;
    private Conflict<K> conflict;
    private List<CraftPattern<K>> support = List.of();
    private boolean cyclic;
    private int size;
    private int edges;

    /** A cycle in a fractional support is a search hint, never a shortage certificate. */
    record Conflict<K>(CraftPattern<K> product, Set<K> cycle, boolean hasJointReturn, V3ReturnMix<K> mix) {}
    record Proposal<K>(CraftPlan<K> plan, Conflict<K> conflict, List<CraftPattern<K>> support) {}

    static <K> CraftPlan<K> tryPlan(CraftGraph<K> graph, PrimaryInputIndex<K> index, long amount,
            CraftPlannerV3.Budget budget) {
        var result = propose(graph, index, amount, budget, 0, Mode.ORDINARY);
        return result == null ? null : result.plan();
    }

    static <K> Proposal<K> propose(CraftGraph<K> graph, PrimaryInputIndex<K> index, long amount,
            CraftPlannerV3.Budget budget, int extra, Mode mode) {
        PlanningCancellation.check();
        if (index == null || index.hasStatefulInputs || graph.hasHostFeedbackSeeds() || !graph.seedOnlyKeys().isEmpty()
                || amount <= 0 || amount > NUMERIC_LIMIT || graph.ordinaryStock(index.keys.get(0)) >= amount)
            return null;
        long width = (long) index.keys.size() + index.patternCount + index.inputCount;
        if (width > CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK || !budget.spend((int) Java17Compat.ceilDiv(width, 4))) return null;
        var model = new V3SupplyColumns<>(graph, index, budget);
        if (!model.collect()) return null;
        // Leave room to visit the competing balances and walk the original closure
        // in both directions if eliminating cyclic columns fails. The reservation
        // is a local slice. It never increases the shared work allowance.
        int exchange = model.rows + model.columns.size() + 2 * (int) Java17Compat.ceilDiv(width, 4);
        int reserve = Math.min(budget.remaining() / 2, exchange);
        var solver = new V3SparseSupply<>(model, amount, budget.slice(budget.remaining() - reserve), extra, mode);
        var plan = solver.solve();
        if (plan == null && !budget.refused && solver.cyclic) {
            plan = V3RecyclingSupply.tryPlan(model, amount, budget.slice(budget.remaining()));
            if (plan == null) plan = V3SupplyExchange.tryPlan(model, amount, budget);
        }
        return new Proposal<>(plan, plan == null ? solver.conflict : null, plan == null ? solver.support : List.of());
    }

    // A terminal-only projection can miss orders that consume part of their
    // own production. Price that use as an ordinary debit. The return edge
    // is omitted from cycle cuts only, never from the material balance.
    static <K> CraftPlan<K> returnTarget(CraftGraph<K> graph, PrimaryInputIndex<K> index, long amount,
            CraftPlannerV3.Budget budget) {
        PlanningCancellation.check();
        long width = (long) index.keys.size() + index.patternCount + index.inputCount;
        if (index.hasStatefulInputs || width > CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK
                || !V3LargeFrontier.admits(graph, index.keys.get(0), amount) || amount > NUMERIC_LIMIT
                || !budget.spend((int) Java17Compat.ceilDiv(width, 4))) return null;
        var model = new V3SupplyColumns<>(graph, index, budget);
        if (!model.collectWithTargetReturn() || !model.hasJointReturn) return null;
        return new V3SparseSupply<>(model, amount, budget, 0, Mode.RETURN).solve();
    }

    private V3SparseSupply(V3SupplyColumns<K> model, long amount, CraftPlannerV3.Budget budget, int extra, Mode mode) {
        this.extra = extra;
        this.mode = mode;
        this.model = model;
        this.amount = amount;
        this.budget = budget;
        int n = model.rows;
        int p = model.columns.size();
        dictionary = new V3SparseDictionary(p, n, budget);
        net = new long[n];
        limits = new long[n];
        counts = new long[p];
        consumers = new int[n];
        producers = new int[n];
        last = new int[p];
        pending = new int[p];
        order = new int[n];
        selected = new int[n];
        consumer = new int[n];
        visited = new int[p];
        hits = extra > 0 ? new int[p] : null;
        int slots = 0;
        for (int j = 0; j < p; j++) {
            var col = model.columns.get(j);
            dictionary.cost(j, col.price);
            for (int i = 0; i < col.rows.length; i++) {
                int row = col.rows[i];
                long units = col.values[i];
                dictionary.add(row, j, units);
                if (units > 0) slots++;
            }
        }
        next = new int[slots];
        column = new int[slots];
        yield = new long[slots];
        for (int k = 0; k < n; k++) {
            long stock = Math.min(NUMERIC_LIMIT, model.stock[model.keys[k]]);
            // Use the real capacity. Only an observed deficit after rounding
            // can justify tightening this proposal's inventory allowance.
            limits[k] = k == 0 ? stock - amount : stock;
            dictionary.supply(k, limits[k]);
        }
    }

    private CraftPlan<K> solve() {
        while (dictionary.solve()) {
            if (!budget.spend(1 + (model.rows + size) / 16)) return null;
            int cycle = topology();
            if (cycle != -1) {
                cyclic = true;
                if (!cut(cycle)) return null;
                continue;
            }
            if (mode == Mode.RETURN) {
                if (size > V3ResidualProof.MAX_RECIPES || !budget.spend(size)) return null;
                var active = new ArrayList<CraftPattern<K>>(size);
                for (int i = 0; i < size; i++) active.add(model.columns.get(selected[i]).route);
                return V3JoinedSupply.returnTarget(model.graph, model.index.keys.get(0), amount, active, budget);
            }
            if (!round()) return null;
            boolean retry = false;
            for (int i = 0; i < net.length; i++) {
                if (net[i] >= 0) continue;
                // A real shortfall first exhausts the relaxed stock allowance.
                // Require extra production only after trying the zero-stock bound.
                long margin = limits[i] > 0 ? Math.min(limits[i], -net[i]) : -net[i];
                if (margin >= NUMERIC_LIMIT || !dictionary.tighten(i, margin)) return null;
                limits[i] -= margin;
                retry = true;
            }
            if (!retry) return restore();
        }
        return null;
    }

    /** Reverse topological order. Only positive support participates in cycle cuts. */
    private int topology() {
        Arrays.fill(consumers, 0);
        Arrays.fill(producers, 0);
        size = edges = 0;
        for (int j = dictionary.nextRecipe(0); j >= 0; j = dictionary.nextRecipe(j + 1)) {
            double value = dictionary.value(j);
            if ((j & 255) == 0) PlanningCancellation.check();
            if (value <= 1e-7) continue;
            visited[j] = 0;
            selected[size++] = j;
            var col = model.columns.get(j);
            pending[j] = 0;
            for (int k = 0; k < col.rows.length; k++) {
                int row = col.rows[k];
                if (col.values[k] < 0) {
                    if (row != 0 || mode != Mode.RETURN) consumers[row]++;
                } else {
                    pending[j]++;
                    column[edges] = j;
                    yield[edges] = col.values[k];
                    next[edges] = producers[row];
                    producers[row] = ++edges;
                }
            }
        }
        int tail = 0;
        for (int i = 0; i < consumers.length; i++) if (consumers[i] == 0) order[tail++] = i;
        for (int head = 0; head < tail; head++) {
            int row = order[head];
            for (int e = producers[row]; e != 0; e = next[e - 1]) {
                int j = column[e - 1];
                if (--pending[j] != 0) continue;
                last[j] = row;
                var col = model.columns.get(j);
                for (int k = 0; k < col.rows.length; k++) {
                    int input = col.rows[k];
                    if (col.values[k] < 0 && (input != 0 || mode != Mode.RETURN)
                            && --consumers[input] == 0) order[tail++] = input;
                }
            }
        }
        if (tail == order.length) return -1;
        for (int a = 0; a < size; a++) if (pending[selected[a]] > 0) return selected[a];
        throw new IllegalStateException("missing cycle");
    }

    /** Follow pending consumers to an actual cycle. Only the selected support matters. */
    private boolean cut(int first) {
        CraftPattern<K> product = null;
        boolean split = false;
        for (int i = 0; i < size; i++) {
            int j = selected[i];
            if (pending[j] == 0) {
                if ((mode == Mode.TRACE || mode == Mode.PARTIAL) && conflict == null) {
                    var route = model.columns.get(j).route;
                    if (route.output().equals(model.index.keys.get(0))) {
                        if (product == null) product = route;
                        else split = true;
                    }
                }
                continue;
            }
            var col = model.columns.get(j);
            for (int k = 0; k < col.rows.length; k++) if (col.values[k] < 0) consumer[col.rows[k]] = j;
        }
        // The partial topological order is dead. Reuse it for the walk
        // and keep the full positive support for a possible split order.
        int[] walk = order;
        int j = first;
        int length = 0;
        while (visited[j] == 0) {
            visited[j] = ++length;
            walk[length - 1] = j;
            var col = model.columns.get(j);
            for (int k = 0; k < col.rows.length; k++) {
                int row = col.rows[k];
                if (col.values[k] > 0 && consumers[row] > 0) {
                    j = consumer[row];
                    break;
                }
            }
        }
        if (product != null) {
            if (!budget.spend(length)) return false;
            var cycle = new HashSet<K>();
            for (int i = visited[j] - 1; i < length; i++) cycle.add(model.columns.get(walk[i]).route.output());
            var mix = split ? mix(product, cycle) : null;
            if (budget.refused) return false;
            if (mix != null && product == mix.product()) {
                // The split has two different roles. Keep the other finisher
                // for the independent repair even if the cyclic one came first.
                for (var p : mix.support()) {
                    if (p != product && p.output().equals(product.output())) {
                        product = p;
                        break;
                    }
                }
            }
            conflict = new Conflict<>(product, cycle, model.hasJointReturn, mix);
            if (mode == Mode.PARTIAL) support = firstSupport();
        }
        double best = Double.POSITIVE_INFINITY;
        int remove = -1;
        int most = 0;
        for (int i = visited[j] - 1; i < length; i++) {
            double score = dictionary.exclusionCost(walk[i]);
            if (budget.refused) return false;
            if (!Double.isFinite(score)) continue;
            // Keep the cost-first cut until its original allowance runs out.
            // In the extension, charge an exclusion across all actual cycles
            // it could have broken instead of repeatedly cutting cheap aliases.
            if (hits != null) {
                int count = ++hits[walk[i]];
                if (budget.remaining() < extra) score /= count;
            }
            // Break as many outstanding dependencies as possible in one cut.
            // Idle co-products have already been removed by the topological pass.
            int outputs = pending[walk[i]];
            if (outputs > most || outputs == most && score < best) {
                most = outputs;
                best = score;
                remove = walk[i];
            }
        }
        return remove >= 0 && dictionary.exclude(remove);
    }

    // Capture the uncut support once. Alternative orientations share the
    // same physical bill but can provide different active primary outputs.
    private List<CraftPattern<K>> firstSupport() {
        if (size > V3CandidateBalance.MAX_PATTERNS) return List.of();
        var routes = new ArrayList<CraftPattern<K>>(size);
        for (int i = 0; i < size; i++) {
            PlanningCancellation.check();
            var col = model.columns.get(selected[i]);
            int added = 1 + col.aliases.size();
            if (routes.size() + added > V3CandidateBalance.MAX_PATTERNS
                    || added > budget.remaining() || !budget.spend(added)) return List.of();
            routes.add(col.route);
            routes.addAll(col.aliases);
        }
        return List.copyOf(routes);
    }

    // Look at every selected finisher, including the first one. The largest
    // cycle-funded whole lot is a pricing hint, never a bound on the split.
    private V3ReturnMix<K> mix(CraftPattern<K> product, Set<K> cycle) {
        if (size > V3ResidualProof.MAX_RECIPES || !budget.spend(size)) return null;
        var support = new ArrayList<CraftPattern<K>>(size);
        CraftPattern<K> alternate = null;
        K start = null;
        long batches = 0;
        for (int i = 0; i < size; i++) {
            int j = selected[i];
            var p = model.columns.get(j).route;
            support.add(p);
            if (!p.output().equals(product.output())) continue;
            double value = dictionary.value(j);
            if (!(value >= batches + 1 && value <= NUMERIC_LIMIT)) continue;
            if (!budget.spend(p.inputs().size())) return null;
            for (var in : p.inputs()) if (cycle.contains(in.key())) {
                alternate = p;
                start = in.key();
                batches = (long) Math.floor(value);
                break;
            }
        }
        return alternate == null ? null : new V3ReturnMix<>(alternate, start, batches, support);
    }

    private boolean round() {
        if (!budget.spend(size + edges + model.rows / 8)) return false;
        for (int k = 0; k < net.length; k++) net[k] = Math.min(NUMERIC_LIMIT, model.stock[model.keys[k]]);
        net[0] -= amount;
        for (int a = 0; a < size; a++) {
            int j = selected[a];
            counts[j] = 0;
            double value = dictionary.value(j);
            if (!Double.isFinite(value) || value > NUMERIC_LIMIT || !apply(j, (long) Math.floor(value + 1e-7))) return false;
        }
        for (int row : order) {
            if (net[row] < 0 && producers[row] != 0) {
                int pick = -1;
                double best = -1;
                for (int e = producers[row]; e != 0; e = next[e - 1]) {
                    double weight = dictionary.value(column[e - 1]) * yield[e - 1];
                    if (weight > best) {
                        best = weight;
                        pick = e - 1;
                    }
                }
                if (!apply(column[pick], Sat.ceilDiv(-net[row], yield[pick]))) return false;
            }
        }
        // A later sibling can top up an earlier co-product when its own batch
        // rounds up. Trim in demand order only after all siblings have fired.
        for (int row : order) {
            for (int e = producers[row]; e != 0; e = next[e - 1]) {
                int j = column[e - 1];
                if (last[j] != row || counts[j] <= 0) continue;
                var col = model.columns.get(j);
                long excess = counts[j];
                for (int k = 0; k < col.rows.length; k++) if (col.values[k] > 0)
                    excess = Math.min(excess, net[col.rows[k]] / col.values[k]);
                if (excess > 0 && !apply(j, -excess)) return false;
            }
        }
        return true;
    }

    private boolean apply(int j, long delta) {
        if (delta == 0) return true;
        if (delta < -counts[j] || delta > NUMERIC_LIMIT - counts[j]) return false;
        counts[j] += delta;
        var col = model.columns.get(j);
        for (int i = 0; i < col.rows.length; i++) {
            long units = col.values[i];
            if (Sat.mul(Math.abs(delta), Math.abs(units)) >= Sat.SAT) return false;
            int row = col.rows[i];
            long updated = net[row] + units * delta;
            if (Math.abs(updated) >= Sat.SAT) return false;
            net[row] = updated;
        }
        return true;
    }

    private boolean needed(CraftPattern<K> route) {
        int row = model.row[model.index.keyId(route.output())];
        return row >= 0 && net[row] < route.outputAmount();
    }

    private CraftPlan<K> restore() {
        var active = new IdentityHashMap<CraftPattern<K>, Long>();
        var loops = new IdentityHashMap<CraftPattern<K>, V3TokenLoop<K>>();
        long[] need = new long[model.stock.length];
        for (int a = 0; a < size; a++) {
            int j = selected[a];
            if (counts[j] <= 0) continue;
            var col = model.columns.get(j);
            var p = col.route;
            for (var alias : col.aliases) {
                if (needed(p)) break;
                p = alias;
            }
            if (!needed(p) || active.put(p, counts[j]) != null) return null;
            if (col.seed >= 0) loops.put(p, new V3TokenLoop<>(p, counts[j], model.index.keys.get(col.seed), List.of()));
            if (!demand(p, counts[j], col.seed, need)) return null;
        }
        for (int a = model.sources - 1; a >= 0; a--) {
            if ((a & 255) == 0) PlanningCancellation.check();
            int k = model.order[a];
            if (need[k] <= model.stock[k]) continue;
            var p = model.sourceRoute(k);
            long copies = Sat.ceilDiv(need[k] - model.stock[k], p.outputAmount());
            if (active.put(p, copies) != null || !demand(p, copies, -1, need)) return null;
        }
        K target = model.index.keys.get(0);
        return V3TokenLoop.replay(model.graph, active, target, amount, loops);
    }

    private boolean demand(CraftPattern<K> p, long count, int seed, long[] need) {
        if (!budget.spend(1 + p.inputs().size() + p.byproducts().size())) return false;
        for (var input : p.inputs()) {
            int k = model.index.keyId(input.key());
            if (model.source[k] < 0) continue;
            long units = k == seed ? input.amount() : Sat.mul(input.amount(), count);
            need[k] = Sat.add(need[k], units);
            if (need[k] >= Sat.SAT) return false;
        }
        return true;
    }
}
