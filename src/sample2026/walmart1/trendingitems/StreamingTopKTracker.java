package sample2026.walmart1.trendingitems;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public class StreamingTopKTracker {

    private final int k;

    private final ConcurrentHashMap<String, AtomicLong> frequencyMap;

    public StreamingTopKTracker(int k) {
        if (k<=0) throw new IllegalArgumentException("k must be positive");
        this.k = k;
        frequencyMap = new ConcurrentHashMap<>();
    }

    public void recordEvent(String itemId) {
        if (itemId == null || itemId.isEmpty())
                throw new IllegalArgumentException("Invalid ItemId");

        frequencyMap.computeIfAbsent(itemId, k -> new AtomicLong(0)).incrementAndGet();
    }

    public List<String> getTopKTrendingItems() {
        PriorityQueue<TrendingItem> minHeap = new PriorityQueue<>(
                (o1, o2) -> {
                    int freqCmp = Long.compare(o1.getFrequency(), o2.getFrequency());
                    if (freqCmp != 0) {
                        return freqCmp;
                    }
                   return o2.getItemId().compareTo(o1.getItemId());

                });
        for (var entry: frequencyMap.entrySet()) {
            minHeap.offer(new TrendingItem(entry.getKey(), entry.getValue().get()));
            if (minHeap.size() > k) minHeap.poll();
        }

        List<String> result = new ArrayList<>();
        while(!minHeap.isEmpty()) {
            result.add(minHeap.poll().getItemId());
        }
        Collections.reverse(result);
        return result;
    }

    public static void main(String[] args) {
        StreamingTopKTracker tracker = new StreamingTopKTracker(3);
        tracker.recordEvent("Item1");
        tracker.recordEvent("Item2");
        tracker.recordEvent("Item8");
        tracker.recordEvent("Item4");
        tracker.recordEvent("Item1");
        tracker.recordEvent("Item2");
        tracker.recordEvent("Item5");
        tracker.recordEvent("Item6");

        System.out.println(tracker.getTopKTrendingItems());
    }
}
