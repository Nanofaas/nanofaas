package it.unimib.datai.nanofaas.controlplaneapi.routing;
public final class PlannedRouteRejectedException extends RuntimeException {
    public PlannedRouteRejectedException(String reason) { super(reason); }
}
