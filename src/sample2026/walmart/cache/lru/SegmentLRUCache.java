package sample2026.walmart.cache.lru;

import java.util.Objects;

public class SegmentLRUCache<K, V> {
    private final int numSegments;
    private final LRUCache<K, V>[] segments;

    public SegmentLRUCache(int totalCapacity) {
        // lets say 800 total capacity
        this(totalCapacity, defaultSegmentCount(totalCapacity));
    }

    private static int defaultSegmentCount(int totalCapacity) {
        if (totalCapacity <= 0) {
            throw new IllegalArgumentException("Total capacity and segments must be greater than 0");
        }
        // Keep at least ~8 entries per shard when possible, capped at 16 segments
        // for 800 total capacity, as per below stmt will be 100
        int targetSegments = Math.max(1, totalCapacity / 8);
        // 100 will be changed to 16 as we capped to 16 segment..
        return Math.min(16, Math.min(totalCapacity, targetSegments));
    }

    public SegmentLRUCache(int totalCapacity, int numSegments) {
        if (totalCapacity <= 0 || numSegments <= 0) {
            throw new IllegalArgumentException("Total capacity and segments must be greater than 0");
        }

        this.numSegments = Math.min(totalCapacity, numSegments);
        this.segments = new LRUCache[this.numSegments];

        int baseCapacity = totalCapacity / this.numSegments;
        int remainder = totalCapacity % this.numSegments;

        for (int i = 0; i < this.numSegments; i++) {
            // Distribute remainder (+1) across the first few segments
            int segmentCapacity = baseCapacity + (i < remainder ? 1 : 0);
            this.segments[i] = new LRUCache<>(segmentCapacity);
        }
    }



    public V get(K key) {
        Objects.requireNonNull(key, "Key cannot be null");
        return getSegment(key).get(key);
    }

    public void put(K key, V value) {
        Objects.requireNonNull(key, "Key cannot be null");
        getSegment(key).put(key, value);
    }

    private LRUCache<K, V> getSegment(K key) {
        int index = (key.hashCode() & Integer.MAX_VALUE) % numSegments;
        return segments[index];
    }
}
