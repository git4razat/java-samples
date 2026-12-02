package sample2026.walmart1.autocomplete;

import java.util.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;

public class ThreadSafeAllProductsAutoComplete {

    private static class TrieNode {
        Map<Character, TrieNode> children = new HashMap<>();
        Product product;

        public Map<Character, TrieNode> getChildren() {
            return children;
        }

        public Product getProduct() {
            return product;
        }

        public void setProduct(Product product) {
            this.product = product;
        }
    }

    private TrieNode rootNode;

    private ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private ReentrantReadWriteLock.WriteLock writeLock = lock.writeLock();
    private ReentrantReadWriteLock.ReadLock readLock = lock.readLock();

    public ThreadSafeAllProductsAutoComplete(List<Product> products) {
        if (products == null || products.isEmpty())
            throw new IllegalArgumentException("Invalid product list");
        rootNode = new TrieNode();
        for (Product product: products) {
            insert(product);
        }
    }

    public boolean isValidProduct(Product product) {
        return product != null && product.getName()!= null && !product.getName().isEmpty() &&
                product.getScore() != null && !product.getScore().isNaN();
    }

    public void insert(Product product) {
        if (!isValidProduct(product)) throw new IllegalArgumentException("Invalid product :: " + product);
        writeLock.lock();
        try {
            TrieNode t = rootNode;
            for (char ch: product.getName().toCharArray()) {
                t.getChildren().putIfAbsent(ch, new TrieNode());
                t = t.getChildren().get(ch);
            }
            t.setProduct(new Product(product.getName(), product.getScore()));
        } finally {
            writeLock.unlock();
        }
    }

    public List<Product> suggestProducts(String prefix) {
        if (prefix == null || prefix.isEmpty())
            throw new IllegalArgumentException("Invalid prefix :: " + prefix);
        readLock.lock();
        try {
            TrieNode t = rootNode;
            for (char ch : prefix.toCharArray()) {
                if (t.getChildren().containsKey(ch)) {
                    t = t.getChildren().get(ch);
                } else {
                    return Collections.emptyList();
                }
            }
            List<Product> result = new ArrayList<>();
            collectProducts(t, result);
            Collections.sort(result);
            return List.copyOf(result);
        } finally {
            readLock.unlock();
        }
    }

    private void collectProducts(TrieNode node, List<Product> result) {
        if (node == null) return;
        if (node.getProduct() != null) result.add(node.getProduct());

        for (TrieNode nextNode : node.getChildren().values()) {
            collectProducts(nextNode, result);
        }
    }

    public static void main(String[] args) {
        List<Product> products = new ArrayList<>();
        products.add(new Product("mobile",1.0));
        products.add(new Product("mouse",1.3));
        products.add(new Product("monitor",1.5));
        products.add(new Product("mousepad",1.8));
        products.add(new Product("modem",1.0));

        ThreadSafeAllProductsAutoComplete system = new ThreadSafeAllProductsAutoComplete(products);
        System.out.println("<<mo>> :: " +system.suggestProducts("mo"));
        System.out.println("<<mou>> :: " +system.suggestProducts("mou"));
    }
}
