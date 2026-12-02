package sample2026.walmart.cache.lfu;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

public class LFUCache<K, V> {

    private static class Node<K, V> {
        K key;
        V value;
        int freq;
        Node<K, V> next;
        Node<K, V> prev;

        Node(K key, V value) {
            this.key = key;
            this.value = value;
            this.freq = 1;
        }
    }

    private static class Bucket<K, V> {
        Node<K, V> head;
        Node<K, V> tail;

        Bucket() {
            head = new Node<>(null, null);
            tail = new Node<>(null, null);
            head.next = tail;
            tail.prev = head;
        }
    }

    private final int capacity;
    private int minFreq = 1;
    private final Map<K, Node<K, V>> map;
    private final Map<Integer, Bucket<K, V>> freqMap;
    private final ReentrantLock lock = new ReentrantLock();

    public LFUCache(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Capacity must be greater than 0");
        }
        this.capacity = capacity;
        this.map = new HashMap<>();
        this.freqMap = new HashMap<>();
    }

    public V get(K key) {
        lock.lock();
        try {
            Node<K, V> node = map.get(key);
            if (node == null) {
                return null;
            }
            updateNodeFrequency(node);
            return node.value;
        } finally {
            lock.unlock();
        }
    }

    public void put(K key, V value) {
        lock.lock();
        try {
            Node<K, V> node = map.get(key);
            if (node != null) {
                node.value = value;
                updateNodeFrequency(node);
                return;
            }

            if (map.size() >= capacity) {
                Bucket<K, V> minFreqBucket = freqMap.get(minFreq);
                Node<K, V> lruNode = removeFromTail(minFreqBucket);
                if (lruNode != null) {
                    map.remove(lruNode.key);
                }
            }

            Node<K, V> newNode = new Node<>(key, value);
            minFreq = 1;
            Bucket<K, V> freqOneBucket = getOrCreateBucket(1);
            addNodeToHead(freqOneBucket, newNode);
            map.put(key, newNode);
        } finally {
            lock.unlock();
        }
    }

    private void updateNodeFrequency(Node<K, V> node) {
        int oldFreq = node.freq;
        Bucket<K, V> oldBucket = freqMap.get(oldFreq);
        removeNode(node);

        if (oldFreq == minFreq && oldBucket.head.next == oldBucket.tail) {
            minFreq++;
        }

        node.freq++;
        Bucket<K, V> newBucket = getOrCreateBucket(node.freq);
        addNodeToHead(newBucket, node);
    }

    private Bucket<K, V> getOrCreateBucket(int freq) {
        return freqMap.computeIfAbsent(freq, k -> new Bucket<>());
    }

    private void removeNode(Node<K, V> node) {
        node.prev.next = node.next;
        node.next.prev = node.prev;
    }

    private void addNodeToHead(Bucket<K, V> bucket, Node<K, V> node) {
        Node<K, V> head = bucket.head;
        node.next = head.next;
        node.prev = head;
        head.next.prev = node;
        head.next = node;
    }

    private Node<K, V> removeFromTail(Bucket<K, V> bucket) {
        if (bucket == null || bucket.head.next == bucket.tail) {
            return null;
        }
        Node<K, V> node = bucket.tail.prev;
        removeNode(node);
        return node;
    }

    public static void main(String[] args) throws InterruptedException {
        System.out.println("--- Test 1: Basic LFU Eviction & LRU Tie-Breaker ---");
        LFUCache<Integer, String> cache = new LFUCache<>(2);

        cache.put(1, "A");
        cache.put(2, "B");
        System.out.println(cache.get(1));   // "A" -> freq(1) = 2
        cache.put(3, "C");                  // evicts 2 (freq=1)
        System.out.println(cache.get(2));   // null
        System.out.println(cache.get(3));   // "C" -> freq(3) = 2
        cache.put(4, "D");                  // tie at freq=2 between 1 and 3 -> evicts 1 (LRU)
        System.out.println(cache.get(1));   // null
        System.out.println(cache.get(3));   // "C"
        System.out.println(cache.get(4));   // "D"

        System.out.println("\n--- Test 2: Updating Existing Key ---");
        LFUCache<String, Integer> strCache = new LFUCache<>(2);
        strCache.put("x", 10);
        strCache.put("y", 20);
        strCache.put("x", 100);             // updates value & bumps freq("x") = 2
        strCache.put("z", 30);              // evicts "y" (freq=1)
        System.out.println(strCache.get("x")); // 100
        System.out.println(strCache.get("y")); // null
        System.out.println(strCache.get("z")); // 30

        System.out.println("\n--- Test 3: Capacity 1 ---");
        LFUCache<Integer, Integer> singleCache = new LFUCache<>(1);
        singleCache.put(1, 10);
        singleCache.put(2, 20);             // evicts 1
        System.out.println(singleCache.get(1)); // null
        System.out.println(singleCache.get(2)); // 20

        System.out.println("\n--- Test 4: Concurrency Test (ExecutorService) ---");
        LFUCache<Integer, String> concurrentCache = new LFUCache<>(50);
        ExecutorService executor = Executors.newFixedThreadPool(10);

        for (int t = 0; t < 10; t++) {
            executor.execute(() -> {
                for (int i = 0; i < 5_000; i++) {
                    int key = i % 100;
                    concurrentCache.put(key, "Val-" + key);
                    concurrentCache.get(key);
                }
            });
        }

        executor.shutdown();
        executor.awaitTermination(10, TimeUnit.SECONDS);
        System.out.println("All threads finished safely!");
    }
}