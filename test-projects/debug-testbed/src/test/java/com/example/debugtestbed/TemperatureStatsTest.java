package com.example.debugtestbed;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TemperatureStatsTest {

    @Test
    void averageFahrenheitShouldExcludeNullReadings() {
        // 0°C = 32°F, 100°C = 212°F
        // Average of 32 and 212 should be 122°F
        List<Double> readings = Arrays.asList(0.0, null, 100.0, null);

        TemperatureStats stats = new TemperatureStats();
        double average = stats.averageFahrenheit(readings);

        assertEquals(122.0, average, 0.01,
                "Average should only consider non-null readings (0°C and 100°C → 32°F and 212°F → avg 122°F)");
    }

    @Test
    void averageFahrenheitAllValid() {
        // 0°C = 32°F, 100°C = 212°F, 50°C = 122°F
        // Average = (32 + 212 + 122) / 3 = 122°F
        List<Double> readings = Arrays.asList(0.0, 100.0, 50.0);

        TemperatureStats stats = new TemperatureStats();
        double average = stats.averageFahrenheit(readings);

        assertEquals(122.0, average, 0.01, "Average of 32, 212, and 122 should be 122°F");
    }
}
