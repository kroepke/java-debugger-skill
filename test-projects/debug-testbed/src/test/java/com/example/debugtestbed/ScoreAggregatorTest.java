package com.example.debugtestbed;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ScoreAggregatorTest {

    @Test
    void aggregateShouldNotMutateInputMaps() {
        Map<String, Integer> map1 = new HashMap<>();
        map1.put("alice", 10);
        map1.put("bob", 20);

        Map<String, Integer> map2 = new HashMap<>();
        map2.put("alice", 5);
        map2.put("charlie", 15);

        // Take a snapshot of map1 before aggregation
        Map<String, Integer> map1Before = new HashMap<>(map1);

        ScoreAggregator aggregator = new ScoreAggregator();
        Map<String, Integer> result = aggregator.aggregate(List.of(map1, map2));

        // The result should have the combined scores
        assertEquals(15, result.get("alice"));
        assertEquals(20, result.get("bob"));
        assertEquals(15, result.get("charlie"));

        // The original map1 must not have been modified
        assertEquals(map1Before, map1, "aggregate() must not modify the input maps");
    }

    @Test
    void aggregateSingleMap() {
        Map<String, Integer> map1 = new HashMap<>();
        map1.put("alice", 10);

        Map<String, Integer> map1Before = new HashMap<>(map1);

        ScoreAggregator aggregator = new ScoreAggregator();
        Map<String, Integer> result = aggregator.aggregate(List.of(map1));

        assertEquals(10, result.get("alice"));
        assertEquals(map1Before, map1, "aggregate() must not modify the input maps");
    }
}
