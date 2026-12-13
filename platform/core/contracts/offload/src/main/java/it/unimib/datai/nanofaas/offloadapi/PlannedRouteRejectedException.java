package it.unimib.datai.nanofaas.offloadapi;
public final class PlannedRouteRejectedException extends RuntimeException {
    public PlannedRouteRejectedException(String reason) { super(reason); }
}
