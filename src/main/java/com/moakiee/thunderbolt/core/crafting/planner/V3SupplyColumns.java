package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Partition a complete ordinary closure into replenishable inputs and competing
 * material balances. The first partition has an explicit, acyclic primary route
 * from input-free recipes. No output from a stock-dependent recipe is assumed free.
 */
final class V3SupplyColumns<K> {
    static final int MAX_ROWS = 2_048;
    static final int MAX_COLUMNS = 8_192;
    private static final int MAX_SLOTS = 64;
    private static final int MAX_ALIASES = 64;

    static final class Column<K> {
        final CraftPattern<K> route;
        final int[] rows;
        final long[] values;
        final double price;
        final int seed;
        final List<CraftPattern<K>> aliases = new ArrayList<>();

        Column(CraftPattern<K> route, int[] rows, long[] values, double price, int seed) {
            this.route = route;
            this.rows = rows;
            this.values = values;
            this.price = price;
            this.seed = seed;
        }
    }

    private record Group<K>(CraftPattern<K> route, List<CraftPattern<K>> aliases) {}

    final CraftGraph<K> graph;
    final PrimaryInputIndex<K> index;
    final CraftPlannerV3.Budget budget;
    final List<Column<K>> columns = new ArrayList<>();
    final int[] keys, source, order, row;
    final long[] stock;
    int rows, sources;
    boolean hasJointReturn;
    private final CraftPattern<K>[] routes;
    private final int[] first, next, owner, waiting;
    private final int[] pending;
    private final int[] touched = new int[MAX_SLOTS + 1];
    private final long[] values;
    private final double[] cost;
    private int edges;

    @SuppressWarnings("unchecked")
    V3SupplyColumns(CraftGraph<K> graph, PrimaryInputIndex<K> index, CraftPlannerV3.Budget budget) {
        this.graph = graph;
        this.index = index;
        this.budget = budget;
        int n = index.keys.size();
        keys = new int[n];
        source = new int[n];
        Arrays.fill(source, -1);
        order = new int[n];
        row = new int[n];
        Arrays.fill(row, -1);
        stock = new long[n];
        routes = (CraftPattern<K>[]) new CraftPattern<?>[index.patternCount];
        first = new int[n];
        next = new int[index.inputCount];
        owner = new int[next.length];
        waiting = new int[routes.length];
        pending = new int[routes.length];
        values = new long[n];
        cost = new double[n];
        Arrays.fill(cost, Double.POSITIVE_INFINITY);
    }

    CraftPattern<K> sourceRoute(int key) { return routes[source[key]]; }

    static boolean fitsSlots(CraftPattern<?> route) {
        return route.inputs().size() <= MAX_SLOTS && route.byproducts().size() <= MAX_SLOTS - route.inputs().size();
    }

    boolean collect() {
        return collect(null, false);
    }

    boolean collectWithTargetReturn() {
        return collect(null, true);
    }

    boolean collectInputs(CraftPattern<K> product) {
        return collect(product, false);
    }

    // A self-consuming product is excluded as an ordinary supply column.
    // Its other inputs can still be priced jointly on the independent graph.
    private boolean collect(CraftPattern<K> product, boolean returnTarget) {
        int n = stock.length;
        for (int k = 0; k < n; k++) {
            if ((k & 127) == 0) PlanningCancellation.check();
            K key = index.keys.get(k);
            stock[k] = graph.ordinaryStock(key);
            int p = index.patternStarts[k];
            for (var route : graph.patternsFor(key)) {
                int id = p++;
                if (!fitsSlots(route)
                        || !key.equals(route.output()) || !V3StockSupport.ordinary(route)) continue;
                if (!route.byproducts().isEmpty() && !budget.spend(route.byproducts().size())) return false;
                boolean usable = route.outputAmount() <= V3SparseSupply.NUMERIC_LIMIT;
                for (var input : route.inputs()) if (input.amount() > V3SparseSupply.NUMERIC_LIMIT) usable = false;
                for (var side : route.byproducts()) if (side.amount() > V3SparseSupply.NUMERIC_LIMIT) usable = false;
                for (int at = index.inputStarts[id]; at < index.inputStarts[id + 1]; at++) {
                    int input = index.inputKeys[at];
                    if (input == k) usable = false;
                    if (input == 0) {
                        boolean joint = k != 0 && !route.byproducts().isEmpty();
                        hasJointReturn |= joint;
                        if (!returnTarget || !joint) usable = false;
                    }
                }
                if (usable) routes[id] = route;
            }
        }
        propagate(false);
        if (source[0] >= 0) return false;
        if (!priceSources()) return false;
        for (int p = 0; p < routes.length; p++) {
            if ((p & 255) == 0) PlanningCancellation.check();
            if (routes[p] != null && V3StockSupport.returnsInput(routes[p]) && seed(routes[p]) < 0)
                routes[p] = null;
        }
        boolean[] supported = propagate(true);
        int[] queue = new int[n];
        row[0] = 0;
        queue[0] = 0;
        rows = 1;
        if (product != null) {
            if (!budget.spend(product.inputs().size())) return false;
            for (var input : product.inputs()) {
                int k = index.keyId(input.key());
                if (k < 0) return false;
                if (source[k] >= 0 || row[k] >= 0) continue;
                if (rows >= MAX_ROWS) return false;
                row[k] = rows;
                queue[rows++] = k;
            }
        }
        var groups = new ArrayList<Group<K>>();
        var physical = new IdentityHashMap<Object, Group<K>>();
        for (int at = 0; at < rows; at++) {
            PlanningCancellation.check();
            int key = queue[at];
            keys[at] = key;
            for (int p = index.patternStarts[key]; p < index.patternStarts[key + 1]; p++) {
                if (!supported[p]) continue;
                var route = routes[p];
                var alias = physical.get(route.source());
                if (alias != null && V3TokenCycles.sameExecution(route, alias.route)) {
                    if (alias.aliases.size() < MAX_ALIASES && alias.route != route) alias.aliases.add(route);
                    continue;
                }
                for (int slot = index.inputStarts[p]; slot < index.inputStarts[p + 1]; slot++) {
                    int input = index.inputKeys[slot];
                    if (source[input] < 0 && row[input] < 0) {
                        if (rows >= MAX_ROWS) return false;
                        queue[rows] = input;
                        row[input] = rows++;
                    }
                }
                if (groups.size() >= MAX_COLUMNS) return false;
                var group = new Group<>(route, new ArrayList<>());
                groups.add(group);
                if (route.source() != null && !route.byproducts().isEmpty()) physical.putIfAbsent(route.source(), group);
            }
        }
        for (var group : groups) {
            if ((columns.size() & 255) == 0) PlanningCancellation.check();
            var built = build(group.route);
            if (built == null) return false;
            built.aliases.addAll(group.aliases);
            columns.add(built);
        }
        return !columns.isEmpty();
    }

    // Compare only suppliers whose inputs already have a price. The chosen
    // route can always be expanded in reverse order, including when several
    // material columns end up buying from the same upstream source.
    private boolean priceSources() {
        for (int i = 0; i < sources; i++) {
            if ((i & 127) == 0) PlanningCancellation.check();
            int key = order[i];
            for (int j = index.patternStarts[key]; j < index.patternStarts[key + 1]; j++) {
                if ((j & 255) == 0) PlanningCancellation.check();
                var route = routes[j];
                if (route == null || V3StockSupport.returnsInput(route)) continue;
                double price = route.executionCost();
                for (var input : route.inputs()) price += cost[index.keyId(input.key())] * input.amount();
                double unit = price / route.outputAmount();
                if (unit < cost[key]) {
                    source[key] = j;
                    cost[key] = unit;
                }
            }
            if (!Double.isFinite(cost[key])) return false;
        }
        return true;
    }

    /** The startup bundle must itself be obtainable on the independent DAG. */
    private int seed(CraftPattern<K> route) {
        if (route.byproducts().size() != 1) return -1;
        var side = route.byproducts().getFirst();
        if (side.key().equals(route.output())) return -1;
        int id = index.keyId(side.key());
        if (id < 0 || source[id] < 0) return -1;
        long required = 0;
        for (var slot : route.inputs())
            if (side.key().equals(slot.key())) required = Sat.add(required, slot.amount());
        return required == side.amount() ? id : -1;
    }

    private boolean[] propagate(boolean useStock) {
        int head = 0, tail = 0;
        edges = 0;
        Arrays.fill(first, 0);
        Arrays.fill(waiting, 0);
        var ready = new boolean[stock.length];
        var enabled = new boolean[routes.length];
        for (int p = 0; p < routes.length; p++) {
            if ((p & 255) == 0) PlanningCancellation.check();
            var route = routes[p];
            if (route == null || !useStock && V3StockSupport.returnsInput(route)) continue;
            int pos = index.inputStarts[p];
            for (var input : route.inputs()) {
                int k = index.inputKeys[pos++];
                if (useStock && stock[k] >= input.amount()) continue;
                owner[edges] = p;
                next[edges] = first[k];
                first[k] = ++edges;
                waiting[p]++;
            }
            if (waiting[p] == 0) pending[tail++] = p;
        }
        int[] output = index.output();
        while (head < tail) {
            if ((head & 255) == 0) PlanningCancellation.check();
            int p = pending[head++];
            enabled[p] = true;
            int k = output[p];
            if (ready[k]) continue;
            ready[k] = true;
            if (!useStock) {
                source[k] = p;
                order[sources++] = k;
            }
            for (int e = first[k]; e != 0; e = next[e - 1]) {
                int q = owner[e - 1];
                if (--waiting[q] == 0) pending[tail++] = q;
            }
        }
        return enabled;
    }

    private int merge(int size, int k, long amount) {
        if (k < 0 || row[k] < 0) return size;
        int id = row[k];
        if (values[id] == 0) touched[size++] = id;
        values[id] += amount;
        return size;
    }

    private Column<K> build(CraftPattern<K> route) {
        int size = merge(0, index.keyId(route.output()), route.outputAmount());
        // Price actual executions and one dispatch per competing column.
        // A free virtual transfer can otherwise circulate at zero cost. A
        // refunded bundle is a one-time purchase, never a marginal input.
        int seed = seed(route);
        double price = 1.0 + route.executionCost();
        for (var side : route.byproducts()) size = merge(size, index.keyId(side.key()), side.amount());
        for (var input : route.inputs()) {
            int key = index.keyId(input.key());
            if (source[key] >= 0 && key != seed) price += input.amount() * cost[key];
            size = merge(size, key, -input.amount());
        }
        int[] ids = Arrays.copyOf(touched, size);
        long[] units = new long[size];
        for (int i = 0; i < size; i++) {
            units[i] = values[ids[i]];
            values[ids[i]] = 0;
            if (units[i] == 0 || Math.abs(units[i]) > V3SparseSupply.NUMERIC_LIMIT) return null;
        }
        if (!Double.isFinite(price)) return null;
        return new Column<>(route, ids, units, price, seed);
    }
}
