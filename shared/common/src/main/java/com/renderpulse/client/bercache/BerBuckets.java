package com.renderpulse.client.bercache;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Render-thread scratch. Reset key order on every pass; never retain slices or RenderTypes. */
final class BerBuckets<K, V> implements AutoCloseable {
    private final Map<K, List<V>> groups = new LinkedHashMap<>();
    private final List<List<V>> pool = new ArrayList<>();
    private boolean inUse;

    BerBuckets<K, V> acquire() {
        if (inUse) return new BerBuckets<K, V>().acquire();
        inUse = true;
        return this;
    }

    void add(K key, V value) {
        List<V> group = groups.get(key);
        if (group == null) {
            group = pool.isEmpty() ? new ArrayList<>() : pool.remove(pool.size() - 1);
            groups.put(key, group);
        }
        group.add(value);
    }

    Map<K, List<V>> groups() {
        return groups;
    }

    @Override
    public void close() {
        for (List<V> group : groups.values()) {
            if (pool.size() < 64 && group.size() <= 4096) {
                group.clear();
                pool.add(group);
            }
        }
        groups.clear();
        inUse = false;
    }
}
