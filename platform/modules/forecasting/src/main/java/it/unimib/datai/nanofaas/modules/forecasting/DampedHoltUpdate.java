package it.unimib.datai.nanofaas.modules.forecasting;

import it.unimib.datai.nanofaas.forecastingapi.HoltUpdate;

/** The native damped Holt update, shared by the trend forecast and by other modules' controllers. */
public final class DampedHoltUpdate implements HoltUpdate {
    @Override
    public State update(Weights weights, State previous, double observed) {
        double projected = previous.level() + weights.damping() * previous.trend();
        double level = weights.level() * observed + (1 - weights.level()) * projected;
        double trend = weights.trend() * (level - previous.level())
                + (1 - weights.trend()) * weights.damping() * previous.trend();
        return new State(level, trend);
    }
}
