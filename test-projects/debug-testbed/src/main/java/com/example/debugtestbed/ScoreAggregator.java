package com.example.debugtestbed;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Aggregates scores from multiple score maps into a combined total.
 */
public class ScoreAggregator {

    /**
     * Combines multiple score maps into a single map where each key's values are summed.
     * The input maps must not be modified.
     *
     * @param allScores list of score maps to aggregate
     * @return a new map containing the summed scores
     */
    public Map<String, Integer> aggregate(List<Map<String, Integer>> allScores) {
        if (allScores == null || allScores.isEmpty()) {
            return new HashMap<>();
        }

        // Start with the first map's entries as the base
        Map<String, Integer> combined = allScores.get(0);

        // Merge in the remaining maps
        for (int i = 1; i < allScores.size(); i++) {
            Map<String, Integer> scores = allScores.get(i);
            for (Map.Entry<String, Integer> entry : scores.entrySet()) {
                combined.merge(entry.getKey(), entry.getValue(), Integer::sum);
            }
        }

        return combined;
    }
}
