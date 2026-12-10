package it.unimib.datai.nanofaas.forecastingapi;

/**
 * Weights for one damped Holt update, shared by the forecasting module and concurrency control.
 * The caller owns initialization, validation and the number of predictions it needs.
 */
public record HoltWeights(double level, double trend, double damping) {
    /** Smoothed level and trend after the readings seen so far. */
    public record State(double level, double trend) {}

    public State update(State previous, double observed) {
        double projected = previous.level() + damping * previous.trend();
        double nextLevel = level * observed + (1 - level) * projected;
        double nextTrend = trend * (nextLevel - previous.level()) + (1 - trend) * damping * previous.trend();
        return new State(nextLevel, nextTrend);
    }
}
