package it.unimib.datai.nanofaas.forecastingapi;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class HoltWeightsTest {
    @Test void updateSmoothsLevelAndDampsTrend() {
        var weights = new HoltWeights(0.5, 0.3, 0.8);
        var first = weights.update(new HoltWeights.State(10, 0), 20);
        assertEquals(15.0, first.level(), 1e-12); assertEquals(1.5, first.trend(), 1e-12);
        var second = weights.update(first, 20);
        assertEquals(18.1, second.level(), 1e-12); assertEquals(1.77, second.trend(), 1e-12);
    }
    @Test void updateMatchesTheFormulaBitForBit() {
        double l = 0.37, t = 0.11, d = 0.93, level = 3.3, trend = -0.7, observed = 7.9;
        var next = new HoltWeights(l, t, d).update(new HoltWeights.State(level, trend), observed);
        double expectedLevel = l * observed + (1 - l) * (level + d * trend);
        assertEquals(expectedLevel, next.level());
        assertEquals(t * (expectedLevel - level) + (1 - t) * d * trend, next.trend());
    }
}
