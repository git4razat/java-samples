package sample2026.walmart1.autocomplete;


import java.util.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;

public class ThreadSafeScoredAutoComplete {

    private static class TrieNode {
        Map<Character, TrieNode> children;
        List<Product> topSuggestions;

        TrieNode() {
            children = new HashMap<>();
            topSuggestions = new ArrayList<>();
        }

        public void updateSuggestions(Product product, int k) {
            if (product == null || product.getName().isEmpty() || product.getScore() == null) {
                throw new IllegalArgumentException("Invalid product details");
            }

            topSuggestions.removeIf(p -> p.getName().equals(product.getName()));
            topSuggestions.add(new Product(product.getName(), product.getScore()));

            Collections.sort(topSuggestions);
            if (topSuggestions.size() > k) {
                topSuggestions.remove(topSuggestions.size() - 1);
                //topSuggestions.subList(k, topSuggestions.size());
            }
        }

        public Map<Character, TrieNode> getChildren() {
            return children;
        }

        public List<Product> getTopSuggestions() {
            return topSuggestions;
        }
    }

    TrieNode rootNode;
    int k;
    ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    ReentrantReadWriteLock.WriteLock writeLock = lock.writeLock();
    ReentrantReadWriteLock.ReadLock readLock = lock.readLock();

    public ThreadSafeScoredAutoComplete(List<Product> products, int k) {
        this.rootNode = new TrieNode();
        this.k = k;

        for (Product product: products) {
            insert(product);
        }

    }

    public boolean isValidProduct(Product product) {
        return product != null && !product.getName().isEmpty() &&
                product.getScore() != null;
    }

    public void insert(Product product) {
        if (!isValidProduct(product)) {
            throw new IllegalArgumentException("Invalid Product - " + product);
        }
        writeLock.lock();
        try {
            TrieNode t = rootNode;
            for (char ch : product.getName().toCharArray()) {
                t.getChildren().putIfAbsent(ch, new TrieNode());
                t = t.getChildren().get(ch);
                t.updateSuggestions(product, this.k);
            }
        } finally {
            writeLock.unlock();
        }
    }

    public List<Product> suggestProducts(String prefix) {
        if (prefix == null || prefix.isEmpty()) throw new IllegalArgumentException("Invalid prefix");
        readLock.lock();
        try {
            TrieNode t = rootNode;
            for (char ch: prefix.toCharArray()) {
                if (t.getChildren().get(ch) == null) {
                    return Collections.emptyList();
                } else {
                    t = t.getChildren().get(ch);
                }
            }
            return List.copyOf(t.topSuggestions);
        } finally {
            readLock.unlock();
        }
    }

    public static void main(String[] args) {
        List<Product> products = new ArrayList<>();
        products.add(new Product("mobile",1.0));
        products.add(new Product("mouse",1.3));
        products.add(new Product("monitor",1.5));
        products.add(new Product("mousepad",1.8));
        products.add(new Product("modem",1.0));

        ThreadSafeScoredAutoComplete system = new ThreadSafeScoredAutoComplete(products, 3);
        System.out.println("mo :: "+system.suggestProducts("mo"));
        System.out.println("mou :: "+system.suggestProducts("mou"));

    }
}
