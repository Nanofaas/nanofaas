package it.unimib.datai.nanofaas.forecastingapi;

/**
 * One damped Holt level/trend update. The forecasting module provides the implementation; the
 * caller owns initialization, weight validation and the number of predictions it needs.
 */
@FunctionalInterface
public interface HoltUpdate {
    /** Level, trend and damping weights of the update. */
    record Weights(double level, double trend, double damping) {}

    /** Smoothed level and trend after the readings seen so far. */
    record State(double level, double trend) {}

    State update(Weights weights, State previous, double observed);
}
