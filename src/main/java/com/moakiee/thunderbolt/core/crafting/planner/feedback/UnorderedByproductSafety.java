package com.moakiee.thunderbolt.core.crafting.planner.feedback;

import com.google.common.collect.Maps;
import com.moakiee.thunderbolt.core.crafting.planner.CraftGraph;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPattern;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPlan;
import com.moakiee.thunderbolt.core.crafting.planner.PlanningCancellation;
import com.moakiee.thunderbolt.core.crafting.planner.Sat;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A material certificate for exporting ordinary byproduct plans without an execution schedule.
 * A successful recursive replay proves one order only; AE2 receives firing counts, not that order.
 *
 * <p>Self returns become net consumption plus a retained seed. Other feedback outputs are excluded
 * from the certificate's supply (they still physically exist). The remaining production net is a
 * DAG. Its final material balance, including the retained seeds, proves that every enabled firing
 * order can finish: a minimal remaining producer always has its net inputs and its seed available.
 * Work depends on graph size and integer bit length, never the requested firing count.
 */
public final class UnorderedByproductSafety {
    private UnorderedByproductSafety() {}

    /** Certifies the expanded recipe vector for stock-backed rings under partial-batch dispatch. */
    public static <K> CraftPlan<K> protectTokenRings(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts,
            Map<K, Long> used, CraftPattern<K> assembly, long amount) {
        return protectTokenRings(graph, counts, used, assembly, amount, null);
    }

    public static <K> CraftPlan<K> protectTokenRingTails(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts,
            Map<K, Long> used, CraftPattern<K> assembly, long amount, Set<K> states) {
        return protectTokenRings(graph, counts, used, assembly, amount, states);
    }

    private static <K> CraftPlan<K> protectTokenRings(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts,
            Map<K, Long> used, CraftPattern<K> assembly, long amount, Set<K> tailStates) {
        if (assembly.hasStatefulInputs() || !assembly.byproducts().isEmpty()
                || counts.getOrDefault(assembly, 0L) <= 0L || amount <= 0L) return null;
        var components = new HashSet<K>();
        for (var input : assembly.inputs()) {
            if (input.key().equals(assembly.output()) || !components.add(input.key())) return null;
        }
        var states = tailStates == null ? tokenStates(counts.keySet(), components, assembly) : tailStates;
        if (states == null || states.isEmpty() || states.contains(assembly.output())) return null;
        for (K component : components) if (states.contains(component)) return null;
        if (!hasRingStock(graph, used)) return null;
        // Assembly inputs without active producers are raw reservations too.
        // Never let a component consumed by another batch finance that batch.
        var outputs = new HashSet<K>();
        for (var pattern : counts.keySet()) outputs.add(pattern.output());
        components.retainAll(outputs);
        return verifyTokenCounts(graph, counts, used, assembly, amount, components, states, tailStates != null);
    }

    private static <K> boolean hasRingStock(CraftGraph<K> graph, Map<K, Long> used) {
        for (var entry : used.entrySet()) {
            if (entry.getValue() <= 0 || entry.getValue() > graph.stock(entry.getKey())) return false;
        }
        return true;
    }

    private static <K> Set<K> tokenStates(Set<CraftPattern<K>> patterns, Set<K> components, CraftPattern<K> assembly) {
        var states = new HashSet<K>();
        for (var pattern : patterns) {
            if (pattern == assembly || components.contains(pattern.output())) continue;
            if (!pattern.byproducts().isEmpty() || pattern.inputs().size() != 1
                    || !BigInteger.ONE.equals(pattern.exactOutputAmount())) return null;
            states.add(pattern.output());
            states.add(pattern.inputs().get(0).key());
        }
        return states;
    }

    private static <K> CraftPlan<K> verifyTokenCounts(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts,
            Map<K, Long> used, CraftPattern<K> assembly, long amount, Set<K> components, Set<K> states,
            boolean allowTails) {
        var gross = new HashMap<K, Long>();
        gross.put(assembly.output(), amount);
        var produced = new HashMap<K, Long>();
        var edges = new HashMap<K, TokenEdge<K>>();
        if (!recordRingFirings(graph, counts, assembly, components, states, gross, produced, edges)) return null;
        for (var entry : gross.entrySet()) {
            K key = entry.getKey();
            // External materials must be paid in full at startup. Only token
            // states, assembly inputs and the final product may rely on supply.
            long supply = states.contains(key) || components.contains(key) || key.equals(assembly.output())
                    ? produced.getOrDefault(key, 0L) : 0L;
            if (entry.getValue() - supply > used.getOrDefault(key, 0L)) return null;
        }
        if (edges.isEmpty() || !liveTokenFlows(edges, used, allowTails)) return null;
        return new CraftPlan<>(true, true, Map.copyOf(counts), Map.copyOf(used), Map.of(), Map.of(),
                Map.copyOf(gross), gross.size(), false);
    }

    private static <K> boolean recordRingFirings(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts,
            CraftPattern<K> assembly, Set<K> components, Set<K> states, Map<K, Long> gross,
            Map<K, Long> produced, Map<K, TokenEdge<K>> edges) {
        try {
            for (var entry : counts.entrySet()) {
                PlanningCancellation.check();
                var pattern = entry.getKey();
                long times = entry.getValue();
                if (times <= 0 || pattern.hasStatefulInputs() || pattern.executionCost() == 0
                        || !graph.patternsFor(pattern.output()).contains(pattern)) return false;
                if (pattern != assembly && !recordTokenEdge(pattern, times, states, components, assembly.output(), edges))
                    return false;
                accumulateTokenMaterials(pattern, times, gross, produced);
            }
        } catch (ArithmeticException outOfRange) {
            return false;
        }
        return true;
    }

    private static <K> void accumulateTokenMaterials(CraftPattern<K> pattern, long times,
            Map<K, Long> gross, Map<K, Long> produced) {
        produced.merge(pattern.output(), Math.multiplyExact(times, pattern.exactOutputAmount().longValueExact()),
                Math::addExact);
        for (var output : pattern.byproducts()) {
            produced.merge(output.key(), Math.multiplyExact(times, output.exactAmount().longValueExact()), Math::addExact);
        }
        for (var input : pattern.inputs()) {
            gross.merge(input.key(), Math.multiplyExact(times, input.exactAmount().longValueExact()), Math::addExact);
        }
    }

    private record TokenEdge<K>(K next, long count) {}

    private static <K> boolean recordTokenEdge(CraftPattern<K> pattern, long times, Set<K> states,
            Set<K> components, K target, Map<K, TokenEdge<K>> edges) {
        K from = null;
        for (var input : pattern.inputs()) {
            K key = input.key();
            if (states.contains(key)) {
                if (from != null || !BigInteger.ONE.equals(input.exactAmount())) return false;
                from = key;
            } else if (key.equals(target) || components.contains(key)) {
                return false; // External inputs must be separately reserved, with no active producer.
            }
        }
        // A batch consuming only reserved raw inputs is always enabled.
        // It may feed the assembly but cannot create or divert a token.
        if (from == null) return components.contains(pattern.output()) && pattern.byproducts().isEmpty()
                && !pattern.inputs().isEmpty() && pattern.executionSlots().isEmpty();
        K next = pattern.output();
        if (!components.contains(next) && !pattern.byproducts().isEmpty()) return false;
        if (components.contains(next)) {
            if (pattern.byproducts().size() != 1) return false;
            var returned = pattern.byproducts().get(0);
            if (!BigInteger.ONE.equals(returned.exactAmount())) return false;
            next = returned.key();
        }
        if (!states.contains(next) || from.equals(next)) return false;
        var previous = edges.get(from);
        if (previous != null && !previous.next.equals(next)) return false;
        edges.put(from, new TokenEdge<>(next, previous == null ? times : Math.addExact(previous.count, times)));
        return true;
    }

    private static <K> boolean liveTokenFlows(Map<K, TokenEdge<K>> edges, Map<K, Long> used, boolean allowTails) {
        var incoming = new HashSet<K>();
        for (var edge : edges.values()) {
            if (!incoming.add(edge.next)) return false;
            var successor = edges.get(edge.next);
            if (!allowTails && (successor == null || successor.count != edge.count)) return false;
        }
        var visited = new HashSet<K>();
        if (allowTails) visitTokenPaths(edges, incoming, visited);
        // Final material balance is nonnegative. At a stalled unfinished edge, its token
        // balance implies that its predecessor is unfinished as well. A path must eventually
        // reach its first edge, whose stock covers every departure. In a cycle this argument
        // visits every state, contradicting conservation of the initial token. Reserved raw
        // inputs and the assembly never consume these tokens, so partial dispatch is also safe.
        for (K start : edges.keySet()) {
            if (!visited.add(start)) continue;
            boolean stocked = used.containsKey(start);
            for (K state = edges.get(start).next; visited.add(state); state = edges.get(state).next) {
                stocked |= used.containsKey(state);
            }
            if (!stocked) return false;
        }
        return true;
    }

    private static <K> void visitTokenPaths(Map<K, TokenEdge<K>> edges, Set<K> incoming, Set<K> visited) {
        for (K start : edges.keySet()) {
            if (incoming.contains(start)) continue;
            for (K state = start; edges.containsKey(state); state = edges.get(state).next) visited.add(state);
        }
    }

    public static <K> CraftPlan<K> protect(CraftGraph<K> graph, CraftPlan<K> plan, K target, long amount) {
        if (!graph.hasByproducts() || !plan.supported() || !plan.usedReusableStock().isEmpty()
                || plan.firings().isEmpty()) return plan;
        boolean hasByproducts = false;
        int activeCount = 0;
        for (var entry : plan.firings().entrySet()) {
            PlanningCancellation.check();
            if (entry.getValue() <= 0) continue;
            activeCount++;
            var pattern = entry.getKey();
            hasByproducts |= !pattern.byproducts().isEmpty();
            var inputs = pattern.inputs();
            for (int i = 0, n = inputs.size(); i < n; i++) {
                var input = inputs.get(i);
                // Tools, containers and private reusable pools have separate runtime contracts.
                if (input.returned() || input.remainder() != null || input.reusableStockSource() != null)
                    return plan;
            }
        }
        if (!hasByproducts) return plan;

        // Dense integer IDs: 0..P-1 for active patterns, P..P+I-1 for items.
        ArrayList<K> itemKeys = new ArrayList<>(Math.max(16, activeCount * 2));
        Map<K, Integer> itemIds = Maps.newHashMapWithExpectedSize(Math.max(16, activeCount * 2));
        int targetId = internItem(target, itemIds, itemKeys);

        @SuppressWarnings("unchecked")
        CraftPattern<K>[] activePatterns = (CraftPattern<K>[]) new CraftPattern<?>[activeCount];
        long[] activeTimes = new long[activeCount];
        int[] patternOutIds = new int[activeCount];
        int[][] patternNetInIds = new int[activeCount][];
        long[][] patternNetInAmts = new long[activeCount][];
        BigInteger[][] patternNetInBig = new BigInteger[activeCount][];
        int[][] patternNetOutIds = new int[activeCount][];
        long[][] patternNetOutAmts = new long[activeCount][];
        BigInteger[][] patternNetOutBig = new BigInteger[activeCount][];

        int edgeCap = Math.max(16, activeCount * 4);
        int[] edgeFrom = new int[edgeCap];
        int[] edgeTo = new int[edgeCap];
        int edgeCount = 0;

        // Track self-return reserves sparsely; most plans have none.
        Map<Integer, BigInteger> reserveByItem = null;

        int[] tmpInIds = new int[8];
        long[] tmpInL = new long[8];
        BigInteger[] tmpInBig = null;
        int[] tmpOutIds = new int[4];
        long[] tmpOutL = new long[4];
        BigInteger[] tmpOutBig = null;

        int pIdx = 0;
        for (var entry : plan.firings().entrySet()) {
            PlanningCancellation.check();
            long times = entry.getValue();
            if (times <= 0) continue;
            var pattern = entry.getKey();
            activePatterns[pIdx] = pattern;
            activeTimes[pIdx] = times;

            var inputs = pattern.inputs();
            int inLen = inputs.size();
            if (tmpInIds.length < inLen) {
                tmpInIds = new int[inLen];
                tmpInL = new long[inLen];
                tmpInBig = null;
            }
            int uniqueIn = 0;
            boolean inOverflow = false;
            for (int s = 0; s < inLen; s++) {
                var input = inputs.get(s);
                int iid = internItem(input.key(), itemIds, itemKeys);
                long amt = input.amount();
                int pos = -1;
                for (int k = 0; k < uniqueIn; k++) {
                    if (tmpInIds[k] == iid) { pos = k; break; }
                }
                if (pos < 0) {
                    tmpInIds[uniqueIn] = iid;
                    tmpInL[uniqueIn] = amt;
                    if (inOverflow) tmpInBig[uniqueIn] = BigInteger.valueOf(amt);
                    uniqueIn++;
                } else if (inOverflow) {
                    tmpInBig[pos] = tmpInBig[pos].add(BigInteger.valueOf(amt));
                } else {
                    long sum = tmpInL[pos] + amt;
                    if (sum < 0L) {
                        inOverflow = true;
                        tmpInBig = new BigInteger[tmpInIds.length];
                        for (int k = 0; k < uniqueIn; k++) tmpInBig[k] = BigInteger.valueOf(tmpInL[k]);
                        tmpInBig[pos] = tmpInBig[pos].add(BigInteger.valueOf(amt));
                    } else {
                        tmpInL[pos] = sum;
                    }
                }
            }

            var byproducts = pattern.byproducts();
            int bpLen = byproducts.size();
            int uniqueOut = 0;
            boolean outOverflow = false;
            if (bpLen > 0) {
                if (tmpOutIds.length < bpLen) {
                    tmpOutIds = new int[bpLen];
                    tmpOutL = new long[bpLen];
                    tmpOutBig = null;
                }
                for (int b = 0; b < bpLen; b++) {
                    var output = byproducts.get(b);
                    int oid = internItem(output.key(), itemIds, itemKeys);
                    long amt = output.amount();
                    int pos = -1;
                    for (int k = 0; k < uniqueOut; k++) {
                        if (tmpOutIds[k] == oid) { pos = k; break; }
                    }
                    if (pos < 0) {
                        tmpOutIds[uniqueOut] = oid;
                        tmpOutL[uniqueOut] = amt;
                        if (outOverflow) tmpOutBig[uniqueOut] = BigInteger.valueOf(amt);
                        uniqueOut++;
                    } else if (outOverflow) {
                        tmpOutBig[pos] = tmpOutBig[pos].add(BigInteger.valueOf(amt));
                    } else {
                        long sum = tmpOutL[pos] + amt;
                        if (sum < 0L) {
                            outOverflow = true;
                            tmpOutBig = new BigInteger[tmpOutIds.length];
                            for (int k = 0; k < uniqueOut; k++) tmpOutBig[k] = BigInteger.valueOf(tmpOutL[k]);
                            tmpOutBig[pos] = tmpOutBig[pos].add(BigInteger.valueOf(amt));
                        } else {
                            tmpOutL[pos] = sum;
                        }
                    }
                }
            }

            // Net out self-returned byproducts into reserve.
            if (uniqueOut > 0) {
                for (int i = 0; i < uniqueIn; i++) {
                    int iid = tmpInIds[i];
                    for (int o = 0; o < uniqueOut; o++) {
                        if (tmpOutIds[o] != iid) continue;
                        if (!inOverflow && !outOverflow) {
                            long returned = Math.min(tmpInL[i], tmpOutL[o]);
                            if (returned > 0L) {
                                if (reserveByItem == null) reserveByItem = new HashMap<>();
                                BigInteger retBig = BigInteger.valueOf(returned);
                                reserveByItem.merge(iid, retBig, BigInteger::max);
                                tmpInL[i] -= returned;
                                // Positive self gain cannot fund the reserve that must exist before that gain.
                                // Ignore any excess in this certificate; physical surplus can only help.
                                tmpOutL[o] = 0L;
                            }
                        } else {
                            BigInteger inVal = inOverflow ? tmpInBig[i] : BigInteger.valueOf(tmpInL[i]);
                            BigInteger outVal = outOverflow ? tmpOutBig[o] : BigInteger.valueOf(tmpOutL[o]);
                            BigInteger returned = inVal.min(outVal);
                            if (returned.signum() > 0) {
                                if (reserveByItem == null) reserveByItem = new HashMap<>();
                                reserveByItem.merge(iid, returned, BigInteger::max);
                                if (inOverflow) tmpInBig[i] = inVal.subtract(returned);
                                else tmpInL[i] = inVal.subtract(returned).longValueExact();
                                if (outOverflow) tmpOutBig[o] = BigInteger.ZERO;
                                else tmpOutL[o] = 0L;
                            }
                        }
                        break;
                    }
                }
            }

            int outId = internItem(pattern.output(), itemIds, itemKeys);
            patternOutIds[pIdx] = outId;

            // Keep every raw input enabling arc, primary output arc, and positive net byproduct arc.
            int neededEdges = edgeCount + uniqueIn + 1 + uniqueOut;
            if (neededEdges > edgeFrom.length) {
                int newCap = Math.max(neededEdges, edgeFrom.length << 1);
                edgeFrom = Arrays.copyOf(edgeFrom, newCap);
                edgeTo = Arrays.copyOf(edgeTo, newCap);
            }
            // Temporarily encode item vertices as -(iid + 1) because total I is not final yet.
            for (int i = 0; i < uniqueIn; i++) {
                edgeFrom[edgeCount] = -(tmpInIds[i] + 1);
                edgeTo[edgeCount] = pIdx;
                edgeCount++;
            }
            edgeFrom[edgeCount] = pIdx;
            edgeTo[edgeCount] = -(outId + 1);
            edgeCount++;

            int positiveOut = 0;
            for (int o = 0; o < uniqueOut; o++) {
                boolean pos = outOverflow ? tmpOutBig[o].signum() > 0 : tmpOutL[o] > 0L;
                if (pos) {
                    edgeFrom[edgeCount] = pIdx;
                    edgeTo[edgeCount] = -(tmpOutIds[o] + 1);
                    edgeCount++;
                    positiveOut++;
                }
            }

            // Store net inputs and positive net outputs compactly.
            int nonZeroIn = 0;
            for (int i = 0; i < uniqueIn; i++) {
                if (inOverflow ? tmpInBig[i].signum() > 0 : tmpInL[i] > 0L) nonZeroIn++;
            }
            int[] netInIds = new int[nonZeroIn];
            if (inOverflow) {
                BigInteger[] netInB = new BigInteger[nonZeroIn];
                int w = 0;
                for (int i = 0; i < uniqueIn; i++) {
                    if (tmpInBig[i].signum() > 0) {
                        netInIds[w] = tmpInIds[i];
                        netInB[w++] = tmpInBig[i];
                    }
                }
                patternNetInBig[pIdx] = netInB;
            } else {
                long[] netInL = new long[nonZeroIn];
                int w = 0;
                for (int i = 0; i < uniqueIn; i++) {
                    if (tmpInL[i] > 0L) {
                        netInIds[w] = tmpInIds[i];
                        netInL[w++] = tmpInL[i];
                    }
                }
                patternNetInAmts[pIdx] = netInL;
            }
            patternNetInIds[pIdx] = netInIds;

            if (positiveOut > 0) {
                int[] netOutIds = new int[positiveOut];
                if (outOverflow) {
                    BigInteger[] netOutB = new BigInteger[positiveOut];
                    int w = 0;
                    for (int o = 0; o < uniqueOut; o++) {
                        if (tmpOutBig[o].signum() > 0) {
                            netOutIds[w] = tmpOutIds[o];
                            netOutB[w++] = tmpOutBig[o];
                        }
                    }
                    patternNetOutBig[pIdx] = netOutB;
                } else {
                    long[] netOutL = new long[positiveOut];
                    int w = 0;
                    for (int o = 0; o < uniqueOut; o++) {
                        if (tmpOutL[o] > 0L) {
                            netOutIds[w] = tmpOutIds[o];
                            netOutL[w++] = tmpOutL[o];
                        }
                    }
                    patternNetOutAmts[pIdx] = netOutL;
                }
                patternNetOutIds[pIdx] = netOutIds;
            }
            pIdx++;
        }

        int itemCount = itemKeys.size();
        int totalNodes = activeCount + itemCount;
        int[] deg = new int[totalNodes];
        for (int e = 0; e < edgeCount; e++) {
            int u = edgeFrom[e];
            int v = edgeTo[e];
            if (u < 0) u = activeCount + (-u - 1);
            if (v < 0) v = activeCount + (-v - 1);
            edgeFrom[e] = u;
            edgeTo[e] = v;
            deg[u]++;
        }
        int[] head = new int[totalNodes + 1];
        for (int i = 0; i < totalNodes; i++) head[i + 1] = head[i] + deg[i];
        int[] pos = Arrays.copyOf(head, totalNodes);
        int[] to = new int[edgeCount];
        for (int e = 0; e < edgeCount; e++) {
            int u = edgeFrom[e];
            to[pos[u]++] = edgeTo[e];
        }

        int[] scc = tarjanScc(totalNodes, head, to);

        long[] balL = new long[itemCount];
        BigInteger[] balBig = null;
        balL[targetId] = amount;
        if (reserveByItem != null) {
            for (var entry : reserveByItem.entrySet()) {
                int iid = entry.getKey().intValue();
                balBig = addBalanceBig(balL, balBig, iid, entry.getValue());
            }
        }
        for (int p = 0; p < activeCount; p++) {
            PlanningCancellation.check();
            long times = activeTimes[p];
            int pScc = scc[p];

            int[] inIds = patternNetInIds[p];
            if (patternNetInBig[p] != null) {
                BigInteger timesBig = BigInteger.valueOf(times);
                BigInteger[] inB = patternNetInBig[p];
                for (int i = 0; i < inIds.length; i++) {
                    balBig = addBalanceBig(balL, balBig, inIds[i], inB[i].multiply(timesBig));
                }
            } else {
                long[] inL = patternNetInAmts[p];
                for (int i = 0; i < inIds.length; i++) {
                    balBig = addBalanceProduct(balL, balBig, inIds[i], inL[i], times, false);
                }
            }

            int outId = patternOutIds[p];
            if (pScc != scc[activeCount + outId]) {
                balBig = addBalanceProduct(balL, balBig, outId, activePatterns[p].outputAmount(), times, true);
            }

            int[] outIds = patternNetOutIds[p];
            if (outIds != null) {
                if (patternNetOutBig[p] != null) {
                    BigInteger timesBig = BigInteger.valueOf(times);
                    BigInteger[] outB = patternNetOutBig[p];
                    for (int o = 0; o < outIds.length; o++) {
                        int oid = outIds[o];
                        if (pScc != scc[activeCount + oid]) {
                            balBig = addBalanceBig(balL, balBig, oid, outB[o].multiply(timesBig).negate());
                        }
                    }
                } else {
                    long[] outL = patternNetOutAmts[p];
                    for (int o = 0; o < outIds.length; o++) {
                        int oid = outIds[o];
                        if (pScc != scc[activeCount + oid]) {
                            balBig = addBalanceProduct(balL, balBig, oid, outL[o], times, true);
                        }
                    }
                }
            }
        }

        var usedStock = plan.usedStock();
        var missingMap = plan.missing();
        Map<K, Long> additional = null;
        for (int iid = 0; iid < itemCount; iid++) {
            K key = itemKeys.get(iid);
            long usedVal = usedStock.getOrDefault(key, 0L);
            long missVal = missingMap.getOrDefault(key, 0L);
            if (balBig == null || balBig[iid] == null) {
                long bal = balL[iid];
                if (bal <= 0L) continue;
                long initial = usedVal + missVal;
                if (initial >= 0L) {
                    long deficit = bal - initial;
                    if (deficit > 0L) {
                        if (additional == null) additional = new HashMap<>();
                        additional.put(key, Math.min(deficit, Sat.SAT));
                    }
                    continue;
                }
            }
            BigInteger balVal = (balBig != null && balBig[iid] != null)
                    ? balBig[iid] : BigInteger.valueOf(balL[iid]);
            BigInteger initial = BigInteger.valueOf(usedVal).add(BigInteger.valueOf(missVal));
            BigInteger deficit = balVal.subtract(initial);
            if (deficit.signum() > 0) {
                if (additional == null) additional = new HashMap<>();
                additional.put(key, deficit.min(BigInteger.valueOf(Sat.SAT)).longValueExact());
            }
        }
        if (additional == null || additional.isEmpty() || allOrdersFinishSmall(plan, target, amount)) return plan;
        Map<K, Long> persistentReserve = conflictFreeFeedbackReserve(graph, plan);
        if (persistentReserve != null) {
            additional.clear();
            additional.putAll(persistentReserve);
            if (additional.isEmpty()) return plan;
        }
        var used = new HashMap<>(plan.usedStock());
        var missing = new HashMap<>(plan.missing());
        var gross = new HashMap<>(plan.grossDemand());
        additional.forEach((key, extra) -> {
            long available = Math.max(0L, graph.stock(key) - used.getOrDefault(key, 0L));
            long draw = Math.min(available, extra);
            if (draw > 0) used.merge(key, draw, Sat::add);
            if (draw < extra) missing.merge(key, extra - draw, Sat::add);
            gross.merge(key, extra, Sat::add);
        });
        return new CraftPlan<>(plan.supported(), plan.feasible() && missing.isEmpty(), plan.firings(),
                Map.copyOf(used), plan.usedReusableStock(), Map.copyOf(missing), Map.copyOf(gross),
                plan.itemsProcessed(), plan.budgetExhausted());
    }

    private static <K> int internItem(K key, Map<K, Integer> itemIds, ArrayList<K> itemKeys) {
        Integer existing = itemIds.get(key);
        if (existing != null) return existing.intValue();
        int id = itemKeys.size();
        itemIds.put(key, id);
        itemKeys.add(key);
        return id;
    }

    private static BigInteger[] addBalanceBig(
            long[] balL, BigInteger[] balBig, int id, BigInteger delta) {
        if (delta.signum() == 0) return balBig;
        if (balBig == null) balBig = new BigInteger[balL.length];
        BigInteger cur = balBig[id] != null ? balBig[id] : BigInteger.valueOf(balL[id]);
        balBig[id] = cur.add(delta);
        return balBig;
    }

    private static BigInteger[] addBalanceProduct(
            long[] balL, BigInteger[] balBig, int id, long a, long b, boolean negate) {
        if (a == 0L || b == 0L) return balBig;
        if (balBig != null && balBig[id] != null) {
            BigInteger prod = BigInteger.valueOf(a).multiply(BigInteger.valueOf(b));
            balBig[id] = negate ? balBig[id].subtract(prod) : balBig[id].add(prod);
            return balBig;
        }
        if (b <= Long.MAX_VALUE / a) {
            long prod = a * b;
            long signed = negate ? -prod : prod;
            long cur = balL[id];
            long next = cur + signed;
            if (((cur ^ next) & (signed ^ next)) >= 0L) {
                balL[id] = next;
                return balBig;
            }
        }
        BigInteger prod = BigInteger.valueOf(a).multiply(BigInteger.valueOf(b));
        return addBalanceBig(balL, balBig, id, negate ? prod.negate() : prod);
    }

    /** Iterative Tarjan SCC on CSR integer graph; assigns dense component IDs to 0..n-1. */
    private static int[] tarjanScc(int n, int[] head, int[] to) {
        int[] index = new int[n];
        int[] low = new int[n];
        int[] scc = new int[n];
        boolean[] onStack = new boolean[n];
        int[] tarjanStack = new int[n];
        int tarjanTop = 0;
        int[] dfsNode = new int[n];
        int[] dfsEdge = new int[n];
        int nextIndex = 1;
        int nextScc = 0;

        for (int root = 0; root < n; root++) {
            if (index[root] != 0) continue;
            int sp = 0;
            dfsNode[0] = root;
            dfsEdge[0] = head[root];
            index[root] = low[root] = nextIndex++;
            tarjanStack[tarjanTop++] = root;
            onStack[root] = true;

            while (sp >= 0) {
                PlanningCancellation.check();
                int u = dfsNode[sp];
                int e = dfsEdge[sp];
                if (e < head[u + 1]) {
                    dfsEdge[sp] = e + 1;
                    int v = to[e];
                    if (index[v] == 0) {
                        index[v] = low[v] = nextIndex++;
                        tarjanStack[tarjanTop++] = v;
                        onStack[v] = true;
                        sp++;
                        dfsNode[sp] = v;
                        dfsEdge[sp] = head[v];
                    } else if (onStack[v] && index[v] < low[u]) {
                        low[u] = index[v];
                    }
                } else {
                    if (low[u] == index[u]) {
                        while (true) {
                            int w = tarjanStack[--tarjanTop];
                            onStack[w] = false;
                            scc[w] = nextScc;
                            if (w == u) break;
                        }
                        nextScc++;
                    }
                    sp--;
                    if (sp >= 0) {
                        int parent = dfsNode[sp];
                        if (low[u] < low[parent]) low[parent] = low[u];
                    }
                }
            }
        }
        return scc;
    }

    /** With one internal consumer per cyclic place, enabled internal firings cannot disable each
     * other. Reserve every external sink before checking the existing compressed prefix witness. */
    private static <K> Map<K, Long> conflictFreeFeedbackReserve(CraftGraph<K> graph, CraftPlan<K> plan) {
        var additional = new HashMap<K, Long>();
        List<CraftPattern<K>> active = new ArrayList<>();
        for (var entry : plan.firings().entrySet()) {
            if (entry.getValue() > 0L) active.add(entry.getKey());
        }
        if (active.size() > 64) return null; // Optional sharper certificate; retain the linear DAG bound.
        for (Set<K> states : ConservativeFeedbackAnalysis.cyclicComponents(active)) {
            PlanningCancellation.check();
            var internal = new ArrayList<CraftPattern<K>>();
            var consumers = new HashMap<K, CraftPattern<K>>();
            for (int i = 0, n = active.size(); i < n; i++) {
                var pattern = active.get(i);
                var inputs = pattern.inputs();
                boolean consumes = false;
                for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                    if (states.contains(inputs.get(s).key())) { consumes = true; break; }
                }
                boolean produces = states.contains(pattern.output());
                if (!produces) {
                    var byproducts = pattern.byproducts();
                    for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
                        if (states.contains(byproducts.get(b).key())) { produces = true; break; }
                    }
                }
                if (!consumes || !produces) continue;
                internal.add(pattern);
                for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                    K key = inputs.get(s).key();
                    if (states.contains(key)) {
                        var prior = consumers.putIfAbsent(key, pattern);
                        if (prior != null && prior != pattern) return null;
                    }
                }
            }
            var demand = new HashMap<K, BigInteger>();
            var supply = new HashMap<K, BigInteger>();
            for (int i = 0, n = active.size(); i < n; i++) {
                var pattern = active.get(i);
                if (internal.contains(pattern)) continue;
                BigInteger times = BigInteger.valueOf(plan.firings().get(pattern));
                var inputs = pattern.inputs();
                for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                    var input = inputs.get(s);
                    if (states.contains(input.key()))
                        add(demand, input.key(), BigInteger.valueOf(input.amount()).multiply(times));
                }
                if (states.contains(pattern.output()))
                    add(supply, pattern.output(), BigInteger.valueOf(pattern.outputAmount()).multiply(times));
                var byproducts = pattern.byproducts();
                for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
                    var output = byproducts.get(b);
                    if (states.contains(output.key()))
                        add(supply, output.key(), BigInteger.valueOf(output.amount()).multiply(times));
                }
            }
            // Final delivery occurs after firing completion, so it cannot steal the live seed.
            if (demand.isEmpty()) continue;
            Map<K, Long> best = null;
            BigInteger bestCost = null;
            BigInteger bestWithdrawal = null;
            for (var option : ConservativeFeedbackAnalysis.fixedCountSchedules(states, internal, plan.firings())) {
                var extra = new HashMap<K, Long>();
                BigInteger cost = BigInteger.ZERO;
                BigInteger withdrawal = BigInteger.ZERO;
                for (K key : states) {
                    BigInteger available = BigInteger.valueOf(plan.usedStock().getOrDefault(key, 0L))
                            .add(BigInteger.valueOf(plan.missing().getOrDefault(key, 0L)))
                            .add(supply.getOrDefault(key, BigInteger.ZERO));
                    BigInteger needed = option.required().getOrDefault(key, BigInteger.ZERO)
                            .add(demand.getOrDefault(key, BigInteger.ZERO));
                    BigInteger deficit = needed.subtract(available).max(BigInteger.ZERO);
                    if (deficit.signum() > 0) {
                        extra.put(key, deficit.min(BigInteger.valueOf(Sat.SAT)).longValueExact());
                        // Choose a certificate against the entire inventory before committing its
                        // reserve. A smaller withdrawal from an exhausted key can require supply
                        // even though another complete certificate fits the unassigned stock.
                        BigInteger free = BigInteger.valueOf(Math.max(0L,
                                graph.stock(key) - plan.usedStock().getOrDefault(key, 0L)));
                        cost = cost.add(deficit.subtract(free).max(BigInteger.ZERO));
                        withdrawal = withdrawal.add(deficit);
                    }
                }
                if (best == null || cost.compareTo(bestCost) < 0
                        || cost.equals(bestCost) && withdrawal.compareTo(bestWithdrawal) < 0) {
                    best = extra;
                    bestCost = cost;
                    bestWithdrawal = withdrawal;
                }
            }
            if (best == null) return null;
            additional.putAll(best);
        }
        return additional;
    }

    private static <K> void add(Map<K, BigInteger> map, K key, BigInteger amount) {
        if (amount.signum() != 0) map.merge(key, amount, BigInteger::add);
    }

    /** Optional exact proof for tiny plans; exceeding either fixed bound retains the DAG certificate. */
    public static <K> boolean allOrdersFinishSmall(CraftPlan<K> plan, K target, long amount) {
        return allOrdersFinishSmall(plan, target, amount, false);
    }

    /** Retain the ordinary executor's stronger whole-pattern-batch contract during cycle recovery. */
    public static <K> boolean allBatchOrdersFinishSmall(CraftPlan<K> plan, K target, long amount) {
        return allOrdersFinishSmall(plan, target, amount, true);
    }

    private static <K> boolean allOrdersFinishSmall(CraftPlan<K> plan, K target, long amount,
            boolean wholeBatches) {
        List<Map.Entry<CraftPattern<K>, Long>> patterns = new ArrayList<>();
        long total = 0;
        for (var entry : plan.firings().entrySet()) {
            long val = entry.getValue();
            if (val <= 0L) continue;
            patterns.add(entry);
            if (patterns.size() > 16 || val > 64 - total) return false;
            total += val;
        }
        var keys = new LinkedHashSet<K>();
        keys.add(target); keys.addAll(plan.usedStock().keySet()); keys.addAll(plan.missing().keySet());
        for (int r = 0, pLen = patterns.size(); r < pLen; r++) {
            var pattern = patterns.get(r).getKey();
            keys.add(pattern.output());
            var inList = pattern.inputs();
            for (int s = 0, sLen = inList.size(); s < sLen; s++) keys.add(inList.get(s).key());
            var bpList = pattern.byproducts();
            for (int b = 0, bLen = bpList.size(); b < bLen; b++) keys.add(bpList.get(b).key());
        }
        var indices = Maps.<K, Integer>newHashMapWithExpectedSize(keys.size());
        for (K key : keys) indices.put(key, indices.size());
        long[] inventory = new long[keys.size()];
        long[][] inputs = new long[patterns.size()][keys.size()], outputs = new long[patterns.size()][keys.size()];
        int[] remaining = new int[patterns.size()];
        try {
            for (K key : keys) inventory[indices.get(key)] = Math.addExact(
                    plan.usedStock().getOrDefault(key, 0L), plan.missing().getOrDefault(key, 0L));
            for (int r = 0; r < patterns.size(); r++) {
                var entry = patterns.get(r); var pattern = entry.getKey();
                if (!pattern.exactOutputAmount().equals(BigInteger.valueOf(pattern.outputAmount()))) return false;
                remaining[r] = entry.getValue().intValue();
                var inList = pattern.inputs();
                for (int s = 0, sLen = inList.size(); s < sLen; s++) {
                    var input = inList.get(s);
                    if (input.returned() || input.reusableStockSource() != null
                            || !input.exactAmount().equals(BigInteger.valueOf(input.amount()))) return false;
                    int k = indices.get(input.key()); inputs[r][k] = Math.addExact(inputs[r][k], input.amount());
                }
                outputs[r][indices.get(pattern.output())] = pattern.outputAmount();
                var bpList = pattern.byproducts();
                for (int b = 0, bLen = bpList.size(); b < bLen; b++) {
                    var output = bpList.get(b);
                    if (!output.exactAmount().equals(BigInteger.valueOf(output.amount()))) return false;
                    int k = indices.get(output.key()); outputs[r][k] = Math.addExact(outputs[r][k], output.amount());
                }
            }
            return everyOrder(remaining, inventory, inputs, outputs, indices.get(target), amount,
                    new HashSet<>(), new int[] {4096}, wholeBatches);
        } catch (ArithmeticException ignored) {
            return false;
        }
    }

    private static boolean everyOrder(int[] remaining, long[] inventory, long[][] inputs,
                                      long[][] outputs, int target, long amount,
                                      Set<IntArrayState> proved, int[] work, boolean wholeBatches) {
        PlanningCancellation.check();
        IntArrayState state = new IntArrayState(remaining.clone());
        if (proved.contains(state)) return true;
        if (--work[0] < 0) return false;
        boolean pending = false, enabled = false;
        for (int r = 0; r < remaining.length; r++) {
            if (remaining[r] == 0) continue;
            pending = true;
            int times = wholeBatches ? remaining[r] : 1;
            boolean ready = true;
            for (int k = 0; k < inventory.length; k++)
                if (inventory[k] < Math.multiplyExact(inputs[r][k], times)) { ready = false; break; }
            if (!ready) continue;
            enabled = true;
            long[] next = inventory.clone();
            for (int k = 0; k < next.length; k++) next[k] = Math.addExact(
                    Math.subtractExact(next[k], Math.multiplyExact(inputs[r][k], times)),
                    Math.multiplyExact(outputs[r][k], times));
            remaining[r] -= times;
            boolean safe = everyOrder(remaining, next, inputs, outputs, target, amount, proved, work, wholeBatches);
            remaining[r] += times;
            if (!safe) return false;
        }
        if (pending ? !enabled : inventory[target] < amount) return false;
        proved.add(state);
        return true;
    }

    private static final class IntArrayState {
        private final int[] values;
        private final int hash;

        private IntArrayState(int[] values) {
            this.values = values;
            this.hash = Arrays.hashCode(values);
        }

        @Override
        public boolean equals(Object other) {
            return this == other || (other instanceof IntArrayState that && Arrays.equals(values, that.values));
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }
}
