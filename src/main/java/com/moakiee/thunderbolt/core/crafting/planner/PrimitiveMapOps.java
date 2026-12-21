package com.moakiee.thunderbolt.core.crafting.planner;

import it.unimi.dsi.fastutil.Hash;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2IntMaps;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import java.util.Map;

/**
 * Isolated fastutil primitive-map bridge loaded only for non-trivial graphs ({@code > LARGE_THRESHOLD}).
 *
 * <p>Keeping all fastutil type references out of small-graph class signatures avoids loading
 * fastutil's class hierarchy during tiny requests (such as 20-node compression DAGs or micro-bench
 * fixtures), while giving medium and large modpack graphs monomorphic concrete open-addressing
 * lookups with zero {@link Integer} boxing.
 */
public final class PrimitiveMapOps {
    public static final int LARGE_THRESHOLD = 64;

    private PrimitiveMapOps() {
    }

    public static <K> Map<K, Integer> newKeyIdMap(int expected) {
        Object2IntOpenHashMap<K> map = new Object2IntOpenHashMap<>(Math.max(16, expected), Hash.FAST_LOAD_FACTOR);
        map.defaultReturnValue(-1);
        return map;
    }

    static <K> Map<K, Integer> upgradeKeyIdMap(Map<K, Integer> source, int expected) {
        Object2IntOpenHashMap<K> map = new Object2IntOpenHashMap<>(
                Math.max(expected, source.size() * 2), Hash.FAST_LOAD_FACTOR);
        map.defaultReturnValue(-1);
        for (Map.Entry<K, Integer> entry : source.entrySet()) {
            map.put(entry.getKey(), entry.getValue().intValue());
        }
        return map;
    }

    static <K> Map<K, Integer> copyKeyIdMap(Map<K, Integer> source) {
        Object2IntOpenHashMap<K> map = new Object2IntOpenHashMap<>(
                (Object2IntOpenHashMap<K>) source, Hash.FAST_LOAD_FACTOR);
        map.defaultReturnValue(-1);
        return map;
    }

    @SuppressWarnings("unchecked")
    public static <K> int getKeyId(Map<K, Integer> map, Object key) {
        return ((Object2IntOpenHashMap<K>) map).getInt(key);
    }

    @SuppressWarnings("unchecked")
    static <K> void putKeyId(Map<K, Integer> map, K key, int id) {
        ((Object2IntOpenHashMap<K>) map).put(key, id);
    }

    /**
     * Single-probe get-or-insert for maps created by {@link #newKeyIdMap} / {@link #upgradeKeyIdMap}.
     * Returns the existing non-negative id if present, or {@code -1} after inserting {@code nextId}.
     */
    @SuppressWarnings("unchecked")
    public static <K> int putKeyIdIfAbsent(Map<K, Integer> map, K key, int nextId) {
        return ((Object2IntOpenHashMap<K>) map).putIfAbsent(key, nextId);
    }

    public static <K> boolean isPrimitiveKeyIdMap(Map<K, Integer> map) {
        return map instanceof Object2IntOpenHashMap<?> primitive && primitive.defaultReturnValue() < 0;
    }

    static <K> Map<CraftPattern<K>, Integer> newPatternIdMap(int expected) {
        Reference2IntOpenHashMap<CraftPattern<K>> map = new Reference2IntOpenHashMap<>(Math.max(16, expected));
        map.defaultReturnValue(-1);
        return map;
    }

    @SuppressWarnings("unchecked")
    static <K> int getPatternId(Map<CraftPattern<K>, Integer> map, CraftPattern<K> pattern) {
        return ((Reference2IntOpenHashMap<CraftPattern<K>>) map).getInt(pattern);
    }

    @SuppressWarnings("unchecked")
    static <K> void putPatternId(Map<CraftPattern<K>, Integer> map, CraftPattern<K> pattern, int id) {
        ((Reference2IntOpenHashMap<CraftPattern<K>>) map).put(pattern, id);
    }

    static <K> boolean isPrimitivePatternMap(Map<CraftPattern<K>, Integer> map) {
        return map instanceof Reference2IntMap<?>;
    }

    @SuppressWarnings("unchecked")
    static <K> int getFootprintId(Map<CraftPattern<K>, Integer> map, CraftPattern<K> pattern) {
        return ((Reference2IntMap<CraftPattern<K>>) map).getInt(pattern);
    }

    static <K> Map<CraftPattern<K>, Integer> newFootprintMap(int expected) {
        Reference2IntOpenHashMap<CraftPattern<K>> map = new Reference2IntOpenHashMap<>(Math.max(16, expected));
        map.defaultReturnValue(0);
        return map;
    }

    @SuppressWarnings("unchecked")
    static <K> Map<CraftPattern<K>, Integer> unmodifiableFootprintMap(Map<CraftPattern<K>, Integer> map) {
        return Reference2IntMaps.unmodifiable((Reference2IntOpenHashMap<CraftPattern<K>>) map);
    }
}
