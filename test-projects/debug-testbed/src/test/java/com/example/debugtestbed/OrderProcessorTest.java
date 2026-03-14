package com.example.debugtestbed;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class OrderProcessorTest {

    @Test
    void calculateTotalShouldNotMutateItemPrices() {
        List<OrderProcessor.OrderItem> items = new ArrayList<>();
        items.add(new OrderProcessor.OrderItem("Widget", 10.00, 2));
        items.add(new OrderProcessor.OrderItem("Gadget", 25.00, 1));

        OrderProcessor processor = new OrderProcessor();
        double total = processor.calculateTotal(items, 0.10); // 10% tax

        // Total should be: (10 * 2 + 25 * 1) * 1.10 = 45 * 1.10 = 49.50
        assertEquals(49.50, total, 0.01, "Total with 10% tax should be 49.50");

        // Prices must not be mutated
        assertEquals(10.00, items.get(0).getPrice(), 0.01,
                "calculateTotal() must not modify item prices");
        assertEquals(25.00, items.get(1).getPrice(), 0.01,
                "calculateTotal() must not modify item prices");
    }

    @Test
    void calculateTotalCalledTwiceShouldReturnSameResult() {
        List<OrderProcessor.OrderItem> items = new ArrayList<>();
        items.add(new OrderProcessor.OrderItem("Widget", 10.00, 1));

        OrderProcessor processor = new OrderProcessor();
        double first = processor.calculateTotal(items, 0.10);
        double second = processor.calculateTotal(items, 0.10);

        assertEquals(first, second, 0.01,
                "Calling calculateTotal twice should return the same result (no side effects)");
    }
}
