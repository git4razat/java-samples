package sample2026.walmart1.autocomplete;

import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

public class SearchAutoCompleteSystem {

    private static class TrieNode {
        Map<Character, TrieNode> children;
        List<String> topSuggestions;

        TrieNode() {
            children = new HashMap<>();
            topSuggestions = new ArrayList<>();
        }

        public void updateSuggestions(String product) {
            topSuggestions.removeIf(p -> p.equals(product));
            topSuggestions.add(product);
            Collections.sort(topSuggestions);

            if (topSuggestions.size() > 3) {
                topSuggestions.remove(topSuggestions.size() - 1);
            }
        }

        public Map<Character, TrieNode> getChildren() {
            return children;
        }

        public List<String> getTopSuggestions() {
            return topSuggestions;
        }
    }

    private TrieNode rootNode;
    private ReentrantReadWriteLock reentrantLock = new ReentrantReadWriteLock();
    private ReentrantReadWriteLock.WriteLock writelock = reentrantLock.writeLock();
    private ReentrantReadWriteLock.ReadLock readlock = reentrantLock.readLock();

    public SearchAutoCompleteSystem(String[] products) {
        if (products == null || products.length == 0) {
            throw new IllegalArgumentException("Invalid Catalog of products");
        }

        rootNode = new TrieNode();

        for (String product: products) {
            insert(product);
        }
    }

    public void insert(String product) {
        if (product == null || product.isEmpty()) {
            return;
        }
        writelock.lock();
        try {
            TrieNode t = rootNode;
            for (char ch : product.toCharArray()) {
                t.getChildren().putIfAbsent(ch, new TrieNode());
                t = t.getChildren().get(ch);
                t.updateSuggestions(product);
            }
        } finally {
            writelock.unlock();
        }
    }

    public List<String> getSuggestions(String prefix) {
        if (prefix == null || prefix.isEmpty()) {
            return Collections.emptyList();
        }
        readlock.lock();
        try {
            TrieNode t = rootNode;
            for (char ch: prefix.toCharArray()) {
                if (t.getChildren().containsKey(ch)) {
                    t = t.getChildren().get(ch);
                } else {
                    return Collections.emptyList();
                }
            }
            return List.copyOf(t.getTopSuggestions());
        } finally {
            readlock.unlock();
        }
    }

    public static void main(String[] args) throws InterruptedException {
        String[] products = {"MOBILE", "MOUSE", "MONEYPOT", "MONITOR", "MOUSEPAD", "MODEM"};
        SearchAutoCompleteSystem system = new SearchAutoCompleteSystem(products);

        System.out.println("1 - " + system.getSuggestions("MO"));
        System.out.println("2 - " + system.getSuggestions("MON"));
        System.out.println("3 - " + system.getSuggestions("MOU"));

        // multi thread testing

        Thread writer1 = new Thread(() -> {
            for (int i  =0; i < 100; i++) {
                system.insert("LAMP_" + i);
                system.insert("LAPTOP_" + i);
            }
        }, "writer1");

        Thread writer2 = new Thread(() -> {
            for (int i  =0; i < 100; i++) {
                system.insert("MOUSE_" + i);
                system.insert("MOBILE_" + i);
            }
        }, "writer2");

        Thread reader1 = new Thread(() -> {
            int totalSeen = 0;
            for (int i = 0; i < 200; i++) {
                List<String> res = system.getSuggestions("MO");
                if (res.size() > 3) {
                    throw new IllegalStateException("Too many suggestions: " + res);
                }
                totalSeen += res.size();
            }
            System.out.println("reader-1 saw " + totalSeen + " suggestions");
        }, "reader1");

        Thread reader2 = new Thread(() -> {
            int totalSeen = 0;
            for (int i = 0; i < 200; i++) {
                List<String> res = system.getSuggestions("LA");
                if (res.size() > 3) {
                    throw new IllegalStateException("Too many suggestions: " + res);
                }
                totalSeen += res.size();
            }
            System.out.println("reader-1 saw " + totalSeen + " suggestions");
        }, "reader2");

        writer1.start();
        writer2.start();
        reader1.start();
        reader2.start();

        writer1.join();
        writer2.join();
        reader1.join();
        reader2.join();

        System.out.println("Done! 'mo' -> " + system.getSuggestions("MO"));
        System.out.println("Done! 'la' -> " + system.getSuggestions("LA"));

    }
}
