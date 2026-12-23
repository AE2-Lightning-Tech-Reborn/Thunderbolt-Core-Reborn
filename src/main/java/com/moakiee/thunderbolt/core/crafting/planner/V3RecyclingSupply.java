package com.moakiee.thunderbolt.core.crafting.planner;

import com.moakiee.thunderbolt.core.crafting.planner.V3SupplyColumns.Column;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * A joint producer can refund its scarce input through conversions paid for
 * by the independent sources. Find such circuits, buy the downstream bill and
 * its startup separately, then certify the resulting original recipes together.
 */
final class V3RecyclingSupply<K> {
    // Ordered backwards from the desired product. Each step consumes one
    // bundle of its state and returns a bundle to the preceding step.
    private record Circuit<K>(List<Column<K>> steps, CraftPattern<K> product, int funded) {}

    private final V3SupplyColumns<K> model;
    private final CraftPlannerV3.Budget budget;
    private final int[] first, next, owner, transfers, link, uses, waiting, pending;
    private final int[] previous, seen, queue, level;
    private final boolean[] reserved;
    private final double[] price, feed;
    private final CraftPattern<K>[] via;
    private final Circuit<K>[] circuits;
    private int size, scanned;

    static <K> CraftPlan<K> compact(CraftGraph<K> graph, PrimaryInputIndex<K> index, long amount,
            CraftPlannerV3.Budget budget) {
        PlanningCancellation.check();
        if (index.hasStatefulInputs || graph.hasHostFeedbackSeeds() || !graph.seedOnlyKeys().isEmpty()
                || amount <= 0 || amount > V3SparseSupply.NUMERIC_LIMIT
                || graph.ordinaryStock(index.keys.get(0)) >= amount
                || !budget.spend(index.keys.size() + index.patternCount + index.inputCount)) return null;
        var model = new V3SupplyColumns<>(graph, index, budget);
        return model.collect() ? tryPlan(model, amount, budget) : null;
    }

    static <K> CraftPlan<K> tryPlan(V3SupplyColumns<K> model, long amount, CraftPlannerV3.Budget budget) {
        if (!budget.spend(model.rows + model.columns.size() / 4)) return null;
        var search = new V3RecyclingSupply<>(model, budget);
        return search.discover() ? search.solve(amount) : null;
    }

    @SuppressWarnings("unchecked")
    private V3RecyclingSupply(V3SupplyColumns<K> model, CraftPlannerV3.Budget budget) {
        this.model = model;
        this.budget = budget;
        int n = model.rows;
        first = new int[n];
        transfers = new int[n];
        waiting = new int[model.columns.size()];
        pending = new int[waiting.length];
        link = new int[waiting.length];
        next = new int[model.index.inputCount];
        owner = new int[next.length];
        queue = new int[n];
        level = new int[n];
        previous = new int[n];
        uses = new int[n];
        reserved = new boolean[n];
        seen = new int[n];
        price = new double[n];
        feed = new double[n];
        via = (CraftPattern<K>[]) new CraftPattern<?>[n];
        circuits = (Circuit<K>[]) new Circuit<?>[n];
    }

    // A growth cycle needs a paid path back to its own product. A different
    // cycle can provide the bulk of the same ingredients. Offer those columns
    // to the joint allocator without granting any additional stock.
    static <K> V3RecyclingSupply<K> replenish(CraftGraph<K> graph, PrimaryInputIndex<K> index,
            CraftPattern<K> product, CraftPlannerV3.Budget budget) {
        if (index == null || index.hasStatefulInputs) return null;
        long width = (long) index.keys.size() + index.patternCount + index.inputCount;
        if (width > CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK || !budget.spend((int) Java17Compat.ceilDiv(width, 4)))
            return null;
        var model = new V3SupplyColumns<>(graph, index, budget);
        if (!model.collectInputs(product) || !budget.spend(model.rows + model.columns.size() / 4)) return null;
        var search = new V3RecyclingSupply<>(model, budget);
        return search.discover() && search.cover(product) ? search : null;
    }

    private boolean cover(CraftPattern<K> product) {
        candidate: for (int i = 0; i < model.rows; i++) {
            var loop = circuits[i];
            if (loop == null || loop.funded < 0) continue;
            PlanningCancellation.check();
            if (!budget.spend(loop.steps.size() + product.inputs().size())) return false;
            Arrays.fill(reserved, false);
            for (var step : loop.steps) reserved[state(step)] = true;
            if (!propagate(i, true)) return false;
            for (var input : product.inputs()) {
                int r = model.row[model.index.keyId(input.key())];
                if (r > 0 && level[r] == 0) continue candidate;
            }
            via[i] = loop.product;
            for (int j = 1; j < loop.steps.size(); j++) {
                var route = loop.steps.get(j).route;
                via[row(route)] = route;
            }
            return true;
        }
        return false;
    }

    boolean independent(K key) {
        int k = model.index.keyId(key);
        return k >= 0 && model.source[k] >= 0;
    }

    CraftPattern<K> supplier(K key) {
        int k = model.index.keyId(key);
        if (k < 0) return null;
        if (model.source[k] >= 0) return model.sourceRoute(k);
        int r = model.row[k];
        return r >= 0 && (level[r] > 0 || reserved[r]) ? via[r] : null;
    }

    private boolean discover() {
        int edges = 0;
        for (int j = 0; j < waiting.length; j++) {
            if ((j & 255) == 0) PlanningCancellation.check();
            var c = model.columns.get(j);
            if (c.seed >= 0) continue;
            for (int i = 0; i < c.rows.length; i++) {
                if (c.values[i] > 0) continue;
                int row = c.rows[i];
                next[edges] = first[row];
                owner[edges] = j;
                first[row] = ++edges;
                waiting[j]++;
                uses[row]++;
                if (c.rows.length == 2) {
                    link[j] = transfers[row];
                    transfers[row] = j + 1;
                }
            }
        }
        if (!budget.spend(Java17Compat.ceilDiv(edges, 4))) return false;
        for (int j = 0; j < waiting.length; j++) {
            var c = model.columns.get(j);
            if (waiting[j] != 1 || c.rows.length < 3) continue;
            PlanningCancellation.check();
            if (!find(j, c)) return false;
        }
        return true;
    }

    private int row(CraftPattern<K> route) {
        return model.row[model.index.keyId(route.output())];
    }

    // Columns contain the primary and side outputs followed by competing inputs.
    private int state(Column<K> c) { return c.rows[c.rows.length - 1]; }
    private long draw(Column<K> c) { return -c.values[c.values.length - 1]; }
    private long stock(int r) { return model.stock[model.keys[r]]; }

    // Search forward from the refunds through exact one-bundle transfers.
    // Start stocked refunds first if several co-products can fill the same tag.
    private boolean find(int j, Column<K> c) {
        int target = state(c), tail = 0;
        seen[target] = j + 1;
        for (int i = 0; i < c.rows.length - 1; i++) {
            int k = c.rows[i];
            seen[k] = j + 1;
            previous[k] = ~i;
            queue[tail++] = k;
            if (stock(k) >= c.values[i]) {
                queue[tail - 1] = queue[0];
                queue[0] = k;
            }
        }
        for (int h = 0; h < tail; h++) {
            int key = queue[h];
            int src = previous[key];
            long units = src < 0 ? c.values[~src] : model.columns.get(src).values[0];
            for (int e = transfers[key]; e != 0; e = link[e - 1]) {
                if ((scanned++ & 7) == 0 && !budget.spend()) return false;
                var transfer = model.columns.get(e - 1);
                if (draw(transfer) != units) continue;
                int dest = transfer.rows[0];
                if (dest == target && transfer.values[0] == draw(c)) {
                    previous[dest] = e - 1;
                    if (!offer(c, dest)) return false;
                } else if (seen[dest] != j + 1) {
                    seen[dest] = j + 1;
                    previous[dest] = e - 1;
                    queue[tail++] = dest;
                }
            }
        }
        return true;
    }

    private boolean offer(Column<K> c, int key) {
        var steps = new ArrayList<Column<K>>();
        steps.add(c);
        int funded = stock(key) >= draw(c) ? 0 : -1;
        do {
            if (!budget.spend()) return false;
            var edge = model.columns.get(previous[key]);
            key = state(edge);
            if (funded < 0 && stock(key) >= draw(edge)) funded = steps.size();
            steps.add(edge);
        } while (previous[key] >= 0);
        if (!budget.spend(1 + c.aliases.size())) return false;
        for (int a = -1; a < c.aliases.size(); a++) {
            var route = a < 0 ? c.route : c.aliases.get(a);
            int product = row(route);
            if (product == key || product < 0) continue;
            var old = circuits[product];
            if (old != null && (old.funded >= 0 || funded < 0)) continue;
            circuits[product] = new Circuit<>(steps, route, funded);
        }
        return true;
    }

    private CraftPlan<K> solve(long amount) {
        var anchors = new ArrayList<Integer>();
        for (int i = 0; i < model.rows; i++) if (circuits[i] != null) anchors.add(i);
        anchors.sort(Comparator.comparingInt((Integer i) -> i == 0 ? Integer.MAX_VALUE : uses[i]).reversed());
        for (int anchor : anchors) {
            PlanningCancellation.check();
            if (budget.refused) break;
            var loop = circuits[anchor];
            Arrays.fill(reserved, false);
            for (var c : loop.steps) reserved[state(c)] = true;
            if (!propagate(anchor, false) || level[0] == 0) continue;
            var plan = expand(amount, anchor, loop);
            if (plan != null) return plan;
        }
        return null;
    }

    // First wave: price replenishable products by their consumption of the
    // circulating source. Second wave: find independent one-off startup routes
    // from real inventory, excluding the materials used by the first wave.
    private boolean propagate(int anchor, boolean quoteOnly) {
        if (!budget.spend(Java17Compat.ceilDiv(model.rows + waiting.length, 8))) return false;
        Arrays.fill(level, 0);
        System.arraycopy(waiting, 0, pending, 0, waiting.length);
        size = 0;
        if (anchor >= 0) {
            price[anchor] = 1;
            level[anchor] = 1;
            queue[size++] = anchor;
        } else {
            for (int i = 0; i < model.rows; i++) {
                if (reserved[i] || stock(i) == 0) continue;
                price[i] = 1.0 / stock(i);
                level[i] = 1;
                queue[size++] = i;
            }
        }
        for (int h = 0; h < size; h++) {
            PlanningCancellation.check();
            int key = queue[h];
            if (anchor >= 0 && level[0] != 0 && level[key] >= level[0]) break;
            int work = 0;
            for (int e = first[key]; e != 0; e = next[e - 1]) {
                int j = owner[e - 1];
                work++;
                if (--pending[j] != 0) continue;
                var c = model.columns.get(j);
                double cost = quoteOnly ? c.price : 0;
                boolean feedback = false;
                for (int i = 0; i < c.rows.length; i++) {
                    int r = c.rows[i];
                    if (c.values[i] < 0) cost -= price[r] * c.values[i];
                    else if (reserved[r] || r == anchor) feedback = true;
                }
                work += c.rows.length + c.aliases.size();
                if (feedback) continue;
                quote(c.route, level[key] + 1, cost, c.price, quoteOnly);
                for (var alias : c.aliases) quote(alias, level[key] + 1, cost, c.price, quoteOnly);
            }
            if (!budget.spend(Java17Compat.ceilDiv(work, 8))) return false;
        }
        return true;
    }

    private void quote(CraftPattern<K> route, int depth, double cost, double external, boolean quoteOnly) {
        int key = row(route);
        if (key < 0) return;
        double unit = cost / route.outputAmount();
        external /= route.outputAmount();
        if (level[key] == 0) {
            queue[size++] = key;
            level[key] = depth;
        } else {
            // A standalone plan has to purchase strictly backwards by level.
            // In a joint model other members of the current layer can offer
            // cheaper inputs too. The model pays for every resulting link.
            if (level[key] < (quoteOnly ? depth - 1 : depth)
                    || unit > price[key] || unit == price[key] && external >= feed[key]) return;
        }
        price[key] = unit;
        feed[key] = external;
        via[key] = route;
    }

    private CraftPlan<K> expand(long amount, int anchor, Circuit<K> loop) {
        var counts = new IdentityHashMap<CraftPattern<K>, Long>();
        long[] need = new long[model.stock.length];
        need[0] = amount;
        if (!purchase(counts, need)) return null;
        long required = need[model.keys[anchor]] - stock(anchor);
        if (required <= 0) return null;
        int start = loop.funded;
        if (start < 0) {
            // No full bundle in stock. Cut the cycle at the first state that
            // can be bought without asking any downstream producer to run.
            for (var c : loop.steps) reserved[state(c)] = false;
            reserved[anchor] = true;
            if (!propagate(-1, false)) return null;
            int best = Integer.MAX_VALUE;
            for (int i = 0; i < loop.steps.size(); i++) {
                int rank = level[state(loop.steps.get(i))];
                if (rank > 1 && rank < best) {
                    best = rank;
                    start = i;
                }
            }
            if (start < 0) return null;
            var paid = loop.steps.get(start);
            need[model.keys[state(paid)]] = draw(paid);
            if (!purchase(counts, need)) return null;
        }
        long n = Sat.ceilDiv(required, loop.product.outputAmount());
        for (int j = 0; j < loop.steps.size(); j++) {
            var p = j == 0 ? loop.product : loop.steps.get(j).route;
            if (!add(counts, p, j <= start ? n : n - 1, need, true)) return null;
        }
        for (int i = model.sources - 1; i >= 0; i--) {
            if ((i & 127) == 0) PlanningCancellation.check();
            int k = model.order[i];
            if (need[k] <= model.stock[k]) continue;
            var p = model.sourceRoute(k);
            long copies = Sat.ceilDiv(need[k] - model.stock[k], p.outputAmount());
            if (!add(counts, p, copies, need, false)) return null;
        }
        return MaterialDagReplay.tryFeedbackPlan(model.graph, counts, model.index.keys.get(0), amount, budget);
    }

    private boolean purchase(IdentityHashMap<CraftPattern<K>, Long> counts, long[] need) {
        for (int i = size - 1; i >= 0; i--) {
            int r = queue[i], k = model.keys[r];
            if (need[k] == 0) continue;
            reserved[r] = true;
            if (need[k] <= model.stock[k] || level[r] == 1) continue;
            var p = via[r];
            long n = Sat.ceilDiv(need[k] - model.stock[k], p.outputAmount());
            if (!add(counts, p, n, need, false)) return false;
        }
        return true;
    }

    private boolean add(IdentityHashMap<CraftPattern<K>, Long> counts, CraftPattern<K> p, long times,
            long[] need, boolean circuit) {
        if (times == 0) return true;
        if (!budget.spend(V3ResidualProof.slots(p)) || counts.merge(p, times, Sat::add) >= Sat.SAT) return false;
        for (var input : p.inputs()) {
            int k = model.index.keyId(input.key());
            if (circuit && model.source[k] < 0) continue;
            need[k] = Sat.add(need[k], Sat.mul(times, input.amount()));
            if (need[k] >= Sat.SAT) return false;
        }
        return true;
    }
}
