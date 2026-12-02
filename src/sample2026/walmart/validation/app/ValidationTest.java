package sample2026.walmart.validation.app;

import sample2026.walmart.validation.engine.CustomValidatorEngine;
import sample2026.walmart.validation.intf.NotBlank;
import sample2026.walmart.validation.intf.Range;

import java.util.List;

public class ValidationTest {

        static class Product {
            @NotBlank(message = "Product name is required")
            private String name;

            @Range(min = 1, max = 1000, message = "Price must be between 1 and 1000")
            private int price;

            public Product(String name, int price) {
                this.name = name;
                this.price = price;
            }
        }

        public static void main(String[] args) {
            CustomValidatorEngine validator = new CustomValidatorEngine();
            Product invalidProduct = new Product("   ", 1500);

            List<String> violations = validator.validate(invalidProduct);
            violations.forEach(System.out::println);
            // Output:
            // name: Product name is required
            // price: Price must be between 1 and 1000
        }
}
