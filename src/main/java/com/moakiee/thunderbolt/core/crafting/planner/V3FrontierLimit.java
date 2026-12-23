package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Conservative caps on one target's output from mandatory leaf draws or
 * a legal dispatch order. They can rule out whole orders and CRAFT_LESS quantity bits.
 * A cap never authorizes a plan or proves the best feasible quantity by itself.
 */
final class V3FrontierLimit {
    private V3FrontierLimit() {}

    /**
     * A safe plan must survive dispatching the sole unary target recipe
     * whenever possible. For b inputs per lot worth a outputs, value x
     * inputs at floor(x/b) * a + (x % b) * price. Dispatching a lot
     * preserves this value plus the target balance. Before any other
     * firing x is less than b, or no target firings remain.
     *
     * A refill making q*b + r inputs for s inputs and t targets must
     * therefore pay q*a - t from s - r units of residue. Decline if the
     * residue can grow. Recipes producing neither key can only lower the
     * balance. This is not a bound for a scheduler enforcing a fixed order.
     */
    static <K> long dispatchUpper(CraftGraph<K> graph, K target, long requested, CraftPlannerV3.Budget budget) {
        var roots = graph.patternsFor(target);
        if (roots.size() != 1 || graph.hasHostFeedbackSeeds() || !graph.seedOnlyKeys().isEmpty()
                || !graph.reusableStock().isEmpty() || graph.sideProducers(target) == null
                || !graph.sideProducers(target).isEmpty() || requested >= Sat.SAT || !budget.spend()) return requested;
        var root = roots.getFirst();
        if (!V3StockSupport.ordinary(root) || root.inputs().size() != 1 || root.executionCost() == 0) return requested;
        var slot = root.inputs().getFirst();
        K key = slot.key();
        long available = graph.stock(key), lot = slot.amount(), yield = root.outputAmount();
        if (key.equals(target) || graph.maySupplyAsSide(key) || available >= Sat.SAT) return requested;
        long price = 0;
        for (var route : graph.patternsFor(key)) {
            PlanningCancellation.check();
            if (!V3StockSupport.ordinary(route) || route.inputs().size() >= budget.remaining()
                    || !budget.spend(1 + route.inputs().size())) return requested;
            long seed = 0, debit = 0;
            int visits = 0;
            for (var input : route.inputs()) {
                if ((++visits & 255) == 0) PlanningCancellation.check();
                if (key.equals(input.key())) seed = Sat.add(seed, input.amount());
                if (target.equals(input.key())) debit = Sat.add(debit, input.amount());
            }
            if (seed >= lot) continue;
            long residue = route.outputAmount() % lot;
            long gain = Sat.mul(yield, route.outputAmount() / lot);
            if (residue > seed || gain >= Sat.SAT) return requested;
            if (gain <= debit) continue;
            if (seed == residue) return requested;
            price = Math.max(price, Sat.ceilDiv(gain - debit, seed - residue));
        }
        // The plan may withdraw less than all the stock. Within a lot
        // the value is monotone, but crossing its boundary may lower it.
        long lots = available / lot;
        long value = Sat.add(Sat.mul(lots, yield), Sat.mul(available % lot, price));
        if (lots > 0) value = Math.max(value, Sat.add(Sat.mul(lots - 1, yield), Sat.mul(lot - 1, price)));
        return Math.min(requested, Sat.add(graph.stock(target), value));
    }

    static <K> boolean leafPreview(CraftGraph<K> graph, CraftPlan<K> candidate) {
        if (candidate == null || candidate.firings().isEmpty() || candidate.missing().isEmpty()) return false;
        for (K key : candidate.missing().keySet()) {
            PlanningCancellation.check();
            if (!graph.patternsFor(key).isEmpty()) return false;
        }
        return true;
    }

    // A partial admission still has the original target and side producers.
    static <K> long mandatory(CraftGraph<K> graph, K target, long amount,
            CraftPlannerV2.SharedCounterBudget shared, Set<CraftPlannerV3.Path> attempts) {
        if (shared.remaining < 16_384) return amount;
        attempts.add(CraftPlannerV3.Path.CAPACITY);
        var budget = new CraftPlannerV3.Budget(shared, 2_048);
        long bound = upper(graph, target, amount, budget);
        return budget.refused ? amount : bound;
    }

    static <K> long upper(CraftGraph<K> graph, K target, long requested, CraftPlannerV3.Budget budget) {
        if (graph.maySupplyAsSide(target) || graph.stock(target) >= Sat.SAT) return requested;
        var required = common(graph, target, false, budget);
        if (required == null || !budget.spend(2 * required.size())) return requested;
        var leaves = new LinkedHashMap<K, Long>();
        int visits = 0;
        for (var slot : required.entrySet()) {
            if ((++visits & 255) == 0) PlanningCancellation.check();
            K key = slot.getKey();
            if (graph.patternsFor(key).isEmpty()) {
                leaves.merge(key, slot.getValue(), Sat::add);
            } else if (!budget.refused && graph.stock(key) == 0 && !key.equals(target)) {
                // Stocked intermediates may satisfy demand without drawing the
                // material used by their recipes, so only recurse through unstocked keys.
                var inputs = common(graph, key, true, budget);
                if (inputs == null || inputs.isEmpty() || !budget.spend(2 * inputs.size())) continue;
                for (var raw : inputs.entrySet())
                    leaves.merge(raw.getKey(), Sat.mul(slot.getValue(), raw.getValue()), Sat::add);
            }
        }
        long upper = Sat.SAT;
        for (var slot : leaves.entrySet()) {
            if ((++visits & 255) == 0) PlanningCancellation.check();
            long stock = graph.stock(slot.getKey());
            if (stock < Sat.SAT) upper = Math.min(upper, Sat.add(graph.stock(target), stock / slot.getValue()));
        }
        var routes = graph.patternsFor(target);
        // For a single primary producer the achievable increase is bounded
        // by whole batches. Round the capacity, never the requested quantity.
        if (upper < Sat.SAT && routes.size() == 1) {
            long batch = routes.getFirst().outputAmount();
            upper -= (upper - graph.stock(target)) % batch;
        }
        return Math.min(requested, upper);
    }

    /**
     * Finds the weakest positive requirement from the same keys shared by all
     * primary routes. Requiring a key that any route can obtain as a byproduct
     * would make the resulting stock cap unsound.
     */
    private static <K> Map<K, Long> common(CraftGraph<K> graph, K key, boolean leavesOnly,
            CraftPlannerV3.Budget budget) {
        Map<K, Long> required = null;
        var routes = graph.patternsFor(key);
        if (routes.size() > V3LargePrices.MAX_CHOICES) return null;
        for (var route : routes) {
            PlanningCancellation.check();
            long yield = route.outputAmount();
            if (route.hasStatefulInputs() || !route.executionSlots().isEmpty()
                    || !CraftPlannerV3.bounded(route.exactOutputAmount(), yield) || route.inputs().size() >= budget.remaining()
                    || !budget.spend(1 + route.inputs().size())) return null;
            var inputs = new LinkedHashMap<K, Long>();
            int visits = 0;
            for (var slot : route.inputs()) {
                if ((++visits & 255) == 0) PlanningCancellation.check();
                K input = slot.key();
                if (required != null && !required.containsKey(input)) continue;
                if (slot.amount() < yield || !CraftPlannerV3.bounded(slot.exactAmount(), slot.amount())
                        || graph.maySupplyAsSide(input)
                        || leavesOnly && !graph.patternsFor(input).isEmpty()) continue;
                // Flooring each slot independently weakens the minimum and stays safe
                // across partial output batches and duplicate ingredient slots.
                inputs.merge(input, slot.amount() / yield, Sat::add);
            }
            if (inputs.isEmpty()) return null;
            if (required != null) {
                if (!budget.spend(inputs.size())) return null;
                var previous = required;
                inputs.replaceAll((k, units) -> Math.min(units, previous.get(k)));
            }
            required = inputs;
        }
        return required;
    }
}
