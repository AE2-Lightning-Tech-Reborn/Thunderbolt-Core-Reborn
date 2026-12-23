package com.moakiee.thunderbolt.core.crafting.planner.feedback;

import static com.moakiee.thunderbolt.core.crafting.planner.PlannerGraphHelpers.compareGraded;
import static com.moakiee.thunderbolt.core.crafting.planner.PlannerGraphHelpers.shortestInputDistances;

import com.moakiee.thunderbolt.core.crafting.planner.CraftGraph;
import com.moakiee.thunderbolt.core.crafting.planner.CraftInput;
import com.moakiee.thunderbolt.core.crafting.planner.CraftOutput;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPattern;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPlan;
import com.moakiee.thunderbolt.core.crafting.planner.Sat;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Charges the initial stock needed to execute the chosen feedback cycles in order. */
public final class FeedbackBootstrap<K> {
    private final CraftGraph<K> graph;
    private final List<K> replayOrder;
    private final List<ConservativeFeedbackAnalysis.Component<K>> components;
    private final List<ConservativeFeedbackAnalysis.FallbackComponent<K>> fallbacks;
    private K cachedDistanceTarget;
    private Map<K, Integer> cachedDistances;

    public FeedbackBootstrap(CraftGraph<K> graph, List<K> replayOrder,
            List<ConservativeFeedbackAnalysis.Component<K>> components,
            List<ConservativeFeedbackAnalysis.FallbackComponent<K>> fallbacks) {
        this.graph = graph;
        this.replayOrder = replayOrder;
        this.components = components;
        this.fallbacks = fallbacks;
    }

    public record Result<K>(CraftPlan<K> plan, Set<K> seedShortfalls) {}

    /**
     * A balanced container cycle still needs one physical state token to start. A purely algebraic
     * flow can otherwise schedule {@code full -> empty -> full} with zero initial containers. When a
     * fired consumed-returning input is refilled by another fired pattern, require one batch from
     * inventory unless some fired acyclic producer supplies either state from outside the pair.
     */
    public Result<K> check(CraftPlan<K> plan, K target, long amount) {
        Map<K, List<CraftPattern<K>>> firedByOutput = null;
        Map<K, Long> used = new HashMap<>(plan.usedStock());
        Map<K, Long> missing = new HashMap<>(plan.missing());
        Set<Set<K>> handled = new java.util.HashSet<>();

        for (Map.Entry<CraftPattern<K>, Long> entry : plan.firings().entrySet()) {
            if (entry.getValue() <= 0) continue;
            CraftPattern<K> consumer = entry.getKey();
            if (!consumer.hasStatefulInputs()) continue;
            var transitions = consumer.inputs();
            for (int ti = 0, tLen = transitions.size(); ti < tLen; ti++) {
                CraftInput<K> transition = transitions.get(ti);
                K remainder = transition.remainder();
                if (remainder == null) continue;
                if (transition.key().equals(remainder)) continue;

                // Only a state transition needs a reverse lookup. Ordinary
                // byproduct plans still go through the prefix checks below.
                if (firedByOutput == null) firedByOutput = indexFirings(plan);
                long refillRequirement = Long.MAX_VALUE;
                var refills = firedByOutput.get(transition.key());
                if (refills != null) {
                    for (int ri = 0, rLen = refills.size(); ri < rLen; ri++) {
                        var refillInputs = refills.get(ri).inputs();
                        for (int ii = 0, iLen = refillInputs.size(); ii < iLen; ii++) {
                            CraftInput<K> refillInput = refillInputs.get(ii);
                            if (remainder.equals(refillInput.key())) {
                                refillRequirement = Math.min(refillRequirement, refillInput.amount());
                            }
                        }
                    }
                }
                if (refillRequirement == Long.MAX_VALUE) continue;

                Set<K> states = Set.of(transition.key(), remainder);
                if (!handled.add(states)) continue;
                if (used.getOrDefault(transition.key(), 0L) > 0
                        || used.getOrDefault(remainder, 0L) > 0
                        || hasExternalBootstrapProducer(states, firedByOutput)) {
                    continue;
                }

                long required = Math.max(1L, Math.min(transition.amount(), refillRequirement));
                K chosen = graph.stock(transition.key()) >= graph.stock(remainder)
                        ? transition.key() : remainder;
                long extracted = Math.min(required, graph.stock(chosen));
                if (extracted > 0) {
                    used.merge(chosen, extracted, Sat::add);
                }
                if (extracted < required) {
                    missing.merge(chosen, required - extracted, Sat::add);
                }
            }
        }

        Set<K> preciselyScheduledStates = enforceConservativeFeedbackBootstrap(
                plan, target, amount, used, missing);
        enforceCanonicalFeedbackFallback(
                plan, target, amount, used, missing, preciselyScheduledStates);
        Set<K> seedShortfalls = enforceSelectedFeedbackPrefixes(
                plan, target, amount, used, missing, preciselyScheduledStates);

        CraftPlan<K> checked = new CraftPlan<>(plan.supported(), missing.isEmpty(), plan.firings(), used,
                plan.usedReusableStock(), missing, plan.grossDemand(), plan.itemsProcessed(),
                plan.budgetExhausted());
        return new Result<>(checked, seedShortfalls);
    }

    private static <K> Map<K, List<CraftPattern<K>>> indexFirings(CraftPlan<K> plan) {
        Map<K, List<CraftPattern<K>>> fired = new HashMap<>();
        plan.firings().forEach((pattern, count) -> {
            if (count > 0) fired.computeIfAbsent(pattern.output(), ignored -> new ArrayList<>(1)).add(pattern);
        });
        return fired;
    }

    private boolean hasExternalBootstrapProducer(
            Set<K> states,
            Map<K, List<CraftPattern<K>>> firedByOutput) {
        for (K state : states) {
            var producers = firedByOutput.getOrDefault(state, List.of());
            for (int p = 0, pLen = producers.size(); p < pLen; p++) {
                var inputs = producers.get(p).inputs();
                boolean consumesCycleState = false;
                for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                    if (states.contains(inputs.get(s).key())) {
                        consumesCycleState = true;
                        break;
                    }
                }
                if (!consumesCycleState) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * An unused alternative can merge a harmless partial return into a larger, unclassified SCC.
     * The compiled SCC checks must not then let its return finance its own first input. Rebuild
     * only the selected material support, and require a concrete prefix for its ordinary cycles.
     * This guard adds supply only; it neither selects growing routes nor credits suppressed returns.
     */
    private Set<K> enforceSelectedFeedbackPrefixes(CraftPlan<K> plan, K target, long amount,
                                                 Map<K, Long> used, Map<K, Long> missing,
                                                 Set<K> alreadyScheduled) {
        boolean hasByproduct = false;
        for (CraftPattern<K> p : plan.firings().keySet()) {
            if (!p.byproducts().isEmpty()) {
                hasByproduct = true;
                break;
            }
        }
        if (!hasByproduct) return Set.of();
        Set<K> seedShortfalls = new LinkedHashSet<>();
        var active = new ArrayList<CraftPattern<K>>(plan.firings().size());
        var firings = plan.firings();
        for (int ri = 0, rLen = replayOrder.size(); ri < rLen; ri++) {
            var routes = graph.patternsFor(replayOrder.get(ri));
            for (int pi = 0, pLen = routes.size(); pi < pLen; pi++) {
                CraftPattern<K> pattern = routes.get(pi);
                if (firings.getOrDefault(pattern, 0L) > 0) active.add(pattern);
            }
        }
        for (Set<K> states : ConservativeFeedbackAnalysis.cyclicComponents(active)) {
            if (alreadyScheduled.containsAll(states)) {
                // Keep the previously certified marking, but still allow its missing seed to be
                // manufactured from stock not committed to the main plan.
                for (K state : states) {
                    if (missing.getOrDefault(state, 0L) > 0) seedShortfalls.add(state);
                }
                continue;
            }
            var internal = new ArrayList<CraftPattern<K>>();
            boolean ordinary = true;
            for (int ai = 0, aLen = active.size(); ai < aLen; ai++) {
                CraftPattern<K> pattern = active.get(ai);
                var inputs = pattern.inputs();
                boolean consumes = false;
                for (int si = 0, sLen = inputs.size(); si < sLen; si++) {
                    if (states.contains(inputs.get(si).key())) {
                        consumes = true;
                        break;
                    }
                }
                if (!consumes) continue;
                boolean produces = states.contains(pattern.output());
                if (!produces) {
                    var byproducts = pattern.byproducts();
                    for (int bi = 0, bLen = byproducts.size(); bi < bLen; bi++) {
                        if (states.contains(byproducts.get(bi).key())) {
                            produces = true;
                            break;
                        }
                    }
                }
                if (!produces) continue;
                if (ordinary && pattern.hasStatefulInputs()) {
                    for (int si = 0, sLen = inputs.size(); si < sLen; si++) {
                        CraftInput<K> input = inputs.get(si);
                        if (input.returned() || input.reusableStockSource() != null) {
                            ordinary = false;
                            break;
                        }
                    }
                }
                internal.add(pattern);
            }
            if (!ordinary || internal.isEmpty()) continue; // Dedicated tool/private-host semantics.
            var order = new ArrayList<K>(states.size());
            for (int ri = 0, rLen = replayOrder.size(); ri < rLen; ri++) {
                K key = replayOrder.get(ri);
                if (states.contains(key)) order.add(key);
            }
            if (order.size() < states.size()) {
                for (K key : states) if (!order.contains(key)) order.add(key);
            }
            var options = ConservativeFeedbackAnalysis.fixedCountSchedules(states, internal, firings);
            var required = chooseFeedbackRequirement(states, order, internal, options,
                    firings, target, amount);
            if (required == null) throw new IllegalStateException("selected feedback has no prefix");
            for (int oi = 0, oLen = order.size(); oi < oLen; oi++) {
                K key = order.get(oi);
                long current = Sat.add(used.getOrDefault(key, 0L), missing.getOrDefault(key, 0L));
                long need = Math.max(current, required.getOrDefault(key, 0L));
                long drawn = Math.min(need, graph.stock(key));
                if (drawn > 0) used.put(key, drawn);
                if (need > drawn) {
                    missing.put(key, need - drawn);
                    seedShortfalls.add(key);
                }
                else missing.remove(key);
            }
        }
        return seedShortfalls;
    }

    /**
     * Reserves one executable initial marking for every proven non-growing ordinary feedback SCC
     * used by this plan. The aggregate solver may erase the state retained after a balanced or lossy
     * round; this postcondition restores the physical token before the first transition.
     *
     * <p>Seed alternatives are the bounded cyclic rotations computed during graph compilation. A
     * state already drawn (or already reported missing) for net demand can serve as that same token,
     * as can a fired acyclic producer entering the SCC from outside. Components not fully used by the
     * chosen firing vector are left to ordinary accounting and the legacy partial-return check.
     */
    private Set<K> enforceConservativeFeedbackBootstrap(
            CraftPlan<K> plan,
            K target,
            long targetAmount,
            Map<K, Long> used,
            Map<K, Long> missing) {
        Set<K> handledStates = new HashSet<>();
        for (ConservativeFeedbackAnalysis.Component<K> component
                : components) {
            boolean active = true;
            for (CraftPattern<K> pattern : component.patterns()) {
                if (plan.firings().getOrDefault(pattern, 0L) <= 0) {
                    active = false;
                    break;
                }
            }
            if (!active) continue;

            List<ConservativeFeedbackAnalysis.ScheduleOption<K>> options =
                    ConservativeFeedbackAnalysis.scheduleOptions(component, plan.firings());
            if (options.isEmpty()) continue;
            Map<K, Long> chosen = chooseFeedbackRequirement(
                    component.states(), component.stateOrder(), component.patterns(), options,
                    plan.firings(), target, targetAmount);
            if (chosen == null) continue;
            handledStates.addAll(component.states());

            // Replace the aggregate net-flow accounting for SCC states with the initial marking of
            // the chosen concrete schedule. This removes intermediary shortages created solely by a
            // cycle cut while retaining every real external sink demand in the formula above.
            replaceFeedbackAccounting(component.stateOrder(), chosen, used, missing);
        }
        return handledStates;
    }

    /**
     * Bounded canonical-prefix fallback for proven non-growing ordinary Petri SCCs. The schedule is
     * reconstructed solely from the graph and actual firing multiset; no search witness or context
     * is carried into a later refill calculation. Complicated nets may receive a non-minimal initial
     * marking, but a missing-free result always has a concrete executable order.
     */
    private void enforceCanonicalFeedbackFallback(
            CraftPlan<K> plan,
            K target,
            long targetAmount,
            Map<K, Long> used,
            Map<K, Long> missing,
            Set<K> preciselyScheduledStates) {
        for (ConservativeFeedbackAnalysis.FallbackComponent<K> component
                : fallbacks) {
            if (!java.util.Collections.disjoint(component.states(), preciselyScheduledStates)) {
                continue;
            }
            if (!hasActiveFeedbackCycle(component, plan.firings())) continue;
            List<ConservativeFeedbackAnalysis.ScheduleOption<K>> options =
                    ConservativeFeedbackAnalysis.scheduleOptions(component, plan.firings());
            if (options.isEmpty()) continue;
            Map<K, Long> chosen = chooseFeedbackRequirement(
                    component.states(), component.stateOrder(), component.patterns(), options,
                    plan.firings(), target, targetAmount);
            if (chosen == null) continue;
            replaceFeedbackAccounting(component.stateOrder(), chosen, used, missing);
            preciselyScheduledStates.addAll(component.states());
        }
    }

    private Map<K, Long> chooseFeedbackRequirement(
            Set<K> states,
            List<K> stateOrder,
            List<CraftPattern<K>> componentPatterns,
            List<ConservativeFeedbackAnalysis.ScheduleOption<K>> options,
            Map<CraftPattern<K>, Long> fired,
            K target,
            long targetAmount) {
        if (options.isEmpty()) return null;
        var internal = new HashSet<>(componentPatterns);
        Map<K, BigInteger> externalSupply = externalFeedbackSupply(states, internal, fired);
        Map<K, BigInteger> externalDemand = externalFeedbackDemand(states, internal, fired, target, targetAmount);
        // Graph distance only breaks ties between different schedules.
        boolean compare = options.size() > 1;
        if (compare && (cachedDistances == null || !target.equals(cachedDistanceTarget))) {
            cachedDistances = shortestInputDistances(graph, target);
            cachedDistanceTarget = target;
        }
        FeedbackRequirement<K> best = null;
        for (ConservativeFeedbackAnalysis.ScheduleOption<K> option : options) {
            Map<K, Long> amounts = new LinkedHashMap<>();
            int firstRank = Integer.MAX_VALUE;
            java.util.NavigableMap<Integer, Long> missingByDistance = new java.util.TreeMap<>();
            java.util.NavigableMap<Integer, Long> usedByDistance = new java.util.TreeMap<>();
            for (int rank = 0; rank < stateOrder.size(); rank++) {
                K key = stateOrder.get(rank);
                BigInteger supply = externalSupply.getOrDefault(key, BigInteger.ZERO);
                BigInteger scheduleNeed = option.required()
                        .getOrDefault(key, BigInteger.ZERO).subtract(supply);
                BigInteger finalNeed = externalDemand.getOrDefault(key, BigInteger.ZERO)
                        .subtract(supply)
                        .subtract(option.delta().getOrDefault(key, BigInteger.ZERO));
                long required = plannerAmount(scheduleNeed.max(finalNeed).max(BigInteger.ZERO));
                if (required > 0L) {
                    amounts.put(key, required);
                    firstRank = Math.min(firstRank, rank);
                }
                if (!compare) continue;
                long stock = graph.stock(key);
                long shortage = Math.max(0L, required - stock);
                int distance = cachedDistances.getOrDefault(key, Integer.MAX_VALUE);
                if (shortage > 0L) {
                    missingByDistance.merge(distance, shortage, Sat::add);
                }
                long stockUsed = Math.min(required, stock);
                if (stockUsed > 0L) {
                    usedByDistance.merge(distance, stockUsed, Sat::add);
                }
            }
            if (!compare) return amounts;
            FeedbackRequirement<K> candidate = new FeedbackRequirement<>(
                    amounts,
                    java.util.Collections.unmodifiableNavigableMap(missingByDistance),
                    java.util.Collections.unmodifiableNavigableMap(usedByDistance),
                    firstRank);
            if (candidate.betterThan(best)) best = candidate;
        }
        return best == null ? null : best.amounts();
    }

    private static int compareFeedbackRequirement(
            FeedbackRequirement<?> left, FeedbackRequirement<?> right) {
        int comparison = compareGraded(
                left.missingByDistance(), right.missingByDistance(), false);
        if (comparison != 0) return comparison;
        comparison = compareGraded(left.usedByDistance(), right.usedByDistance(), true);
        if (comparison != 0) return comparison;
        // Rotations of one fixed feedback firing vector have identical execution counts. Prefer
        // the smaller concrete startup marking only after every declared objective tier ties; this
        // also avoids choosing an unnecessarily stateful read-arc rotation.
        comparison = Integer.compare(left.amounts().size(), right.amounts().size());
        if (comparison != 0) return comparison;
        return Integer.compare(left.firstRank(), right.firstRank());
    }

    private void replaceFeedbackAccounting(
            List<K> stateOrder,
            Map<K, Long> requirement,
            Map<K, Long> used,
            Map<K, Long> missing) {
        for (K key : stateOrder) {
            used.remove(key);
            missing.remove(key);
            long required = requirement.getOrDefault(key, 0L);
            long extracted = Math.min(required, graph.stock(key));
            if (extracted > 0L) used.put(key, extracted);
            if (extracted < required) missing.put(key, required - extracted);
        }
    }

    private record FeedbackRequirement<K>(
            Map<K, Long> amounts,
            java.util.NavigableMap<Integer, Long> missingByDistance,
            java.util.NavigableMap<Integer, Long> usedByDistance,
            int firstRank) {
        boolean betterThan(FeedbackRequirement<K> other) {
            if (other == null) return true;
            return compareFeedbackRequirement(this, other) < 0;
        }
    }

    private boolean hasActiveFeedbackCycle(
            ConservativeFeedbackAnalysis.FallbackComponent<K> component,
            Map<CraftPattern<K>, Long> fired) {
        Map<K, LinkedHashSet<K>> edges = new LinkedHashMap<>();
        Map<K, Integer> indegree = new LinkedHashMap<>();
        for (K state : component.stateOrder()) {
            edges.put(state, new LinkedHashSet<>());
            indegree.put(state, 0);
        }
        for (CraftPattern<K> pattern : component.patterns()) {
            if (fired.getOrDefault(pattern, 0L) <= 0L) continue;
            List<K> outputs = new ArrayList<>();
            if (component.states().contains(pattern.output())) outputs.add(pattern.output());
            for (CraftOutput<K> output : pattern.byproducts()) {
                if (component.states().contains(output.key())) outputs.add(output.key());
            }
            for (CraftInput<K> input : pattern.inputs()) {
                if (!component.states().contains(input.key())) continue;
                for (K output : outputs) {
                    if (edges.get(input.key()).add(output)) {
                        indegree.merge(output, 1, Integer::sum);
                    }
                }
            }
        }
        Deque<K> ready = new ArrayDeque<>();
        for (K state : component.stateOrder()) {
            if (indegree.getOrDefault(state, 0) == 0) ready.addLast(state);
        }
        int removed = 0;
        while (!ready.isEmpty()) {
            K state = ready.removeFirst();
            removed++;
            for (K output : edges.getOrDefault(state, new LinkedHashSet<>())) {
                int remaining = indegree.merge(output, -1, Integer::sum);
                if (remaining == 0) ready.addLast(output);
            }
        }
        return removed < component.states().size();
    }

    /** Supply that can be scheduled before the feedback component without consuming its state. */
    private Map<K, BigInteger> externalFeedbackSupply(
            Set<K> states,
            Set<CraftPattern<K>> internal,
            Map<CraftPattern<K>, Long> fired) {
        Map<K, BigInteger> result = new HashMap<>();
        for (Map.Entry<CraftPattern<K>, Long> entry : fired.entrySet()) {
            CraftPattern<K> pattern = entry.getKey();
            long times = entry.getValue();
            if (times <= 0 || internal.contains(pattern)) continue;
            boolean consumesState = false;
            var inputs = pattern.inputs();
            for (int si = 0, sLen = inputs.size(); si < sLen; si++) {
                if (states.contains(inputs.get(si).key())) {
                    consumesState = true;
                    break;
                }
            }
            if (consumesState) continue;

            if (states.contains(pattern.output())) {
                mergeProduct(result, pattern.output(), pattern.outputAmount(), times);
            }
            var byproducts = pattern.byproducts();
            for (int bi = 0, bLen = byproducts.size(); bi < bLen; bi++) {
                CraftOutput<K> output = byproducts.get(bi);
                if (states.contains(output.key())) {
                    mergeProduct(result, output.key(), output.amount(), times);
                }
            }
        }
        return result;
    }

    /** Demand scheduled after the feedback component, including the top-level requested state. */
    private Map<K, BigInteger> externalFeedbackDemand(
            Set<K> states,
            Set<CraftPattern<K>> internal,
            Map<CraftPattern<K>, Long> fired,
            K target,
            long targetAmount) {
        Map<K, BigInteger> result = new HashMap<>();
        if (states.contains(target) && targetAmount > 0L) {
            result.put(target, BigInteger.valueOf(targetAmount));
        }
        for (Map.Entry<CraftPattern<K>, Long> entry : fired.entrySet()) {
            CraftPattern<K> pattern = entry.getKey();
            long times = entry.getValue();
            if (times <= 0L || internal.contains(pattern)) continue;
            var inputs = pattern.inputs();
            for (int si = 0, sLen = inputs.size(); si < sLen; si++) {
                CraftInput<K> input = inputs.get(si);
                if (!states.contains(input.key())) continue;
                result.merge(input.key(), BigInteger.valueOf(input.unitsFor(times)), BigInteger::add);
            }
        }
        return result;
    }

    private static <K> void mergeProduct(
            Map<K, BigInteger> values, K key, long amount, long times) {
        values.merge(key,
                BigInteger.valueOf(amount).multiply(BigInteger.valueOf(times)),
                BigInteger::add);
    }

    private static long plannerAmount(BigInteger amount) {
        return amount.compareTo(BigInteger.valueOf(Sat.SAT)) >= 0
                ? Sat.SAT
                : amount.longValueExact();
    }
}
