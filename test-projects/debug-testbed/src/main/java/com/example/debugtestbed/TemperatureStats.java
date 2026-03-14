package com.example.debugtestbed;

import java.util.List;

/**
 * Computes statistics over temperature readings.
 * Readings may contain null values representing sensor failures, which should be ignored.
 */
public class TemperatureStats {

    /**
     * Converts a list of Celsius readings to Fahrenheit and computes the average.
     * Null entries represent failed sensor readings and should be excluded from the calculation.
     *
     * @param celsiusReadings list of temperature readings (may contain nulls)
     * @return average temperature in Fahrenheit, or 0.0 if no valid readings
     */
    public double averageFahrenheit(List<Double> celsiusReadings) {
        if (celsiusReadings == null || celsiusReadings.isEmpty()) {
            return 0.0;
        }

        double sum = 0.0;
        int validCount = 0;

        for (Double celsius : celsiusReadings) {
            if (celsius != null) {
                double fahrenheit = celsius * 9.0 / 5.0 + 32.0;
                sum += fahrenheit;
                validCount++;
            }
        }

        if (validCount == 0) {
            return 0.0;
        }

        return sum / celsiusReadings.size();
    }
}
