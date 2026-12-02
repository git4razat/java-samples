package sample2026.walmart1.autocomplete;

import java.util.ArrayList;
import java.util.List;

public class Product implements Comparable<Product> {
    private String name;
    private Double score = 0.0;

    public Product(String name, Double score) {
        this.name = name;
        this.score = score;
    }

    @Override
    public int compareTo(Product o) {
        if (Double.compare(this.score, o.score) != 0.0) {
            return o.score.compareTo(this.score);
        }
        return o.name.compareTo(this.name);
    }

    public String getName() {
        return name;
    }

    public Double getScore() {
        return score;
    }

    @Override
    public String toString() {
        return "Product{" +
                "name='" + name + '\'' +
                ", score=" + score +
                '}';
    }
}
