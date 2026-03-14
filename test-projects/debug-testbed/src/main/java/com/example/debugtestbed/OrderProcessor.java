package com.example.debugtestbed;

import java.util.List;

/**
 * Processes orders and calculates totals with tax.
 */
public class OrderProcessor {

    /**
     * Represents an item in an order.
     */
    public static class OrderItem {
        private final String name;
        private double price;
        private final int quantity;

        public OrderItem(String name, double price, int quantity) {
            this.name = name;
            this.price = price;
            this.quantity = quantity;
        }

        public String getName() { return name; }
        public double getPrice() { return price; }
        public void setPrice(double price) { this.price = price; }
        public int getQuantity() { return quantity; }
    }

    /**
     * Calculates the total price of all items including tax.
     * This method must not modify the items — it should only read their prices.
     *
     * @param items    the order items
     * @param taxRate  the tax rate as a decimal (e.g., 0.1 for 10%)
     * @return the total price including tax
     */
    public double calculateTotal(List<OrderItem> items, double taxRate) {
        double total = 0;

        for (OrderItem item : items) {
            // Apply tax to each item's price
            item.setPrice(item.getPrice() * (1 + taxRate));
            total += item.getPrice() * item.getQuantity();
        }

        return total;
    }
}
