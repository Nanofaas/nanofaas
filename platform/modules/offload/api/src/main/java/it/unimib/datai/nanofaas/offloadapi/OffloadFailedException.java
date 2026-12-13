package it.unimib.datai.nanofaas.offloadapi;

import it.unimib.datai.nanofaas.controlplaneapi.routing.RemoteInvocationException;

public class OffloadFailedException extends RemoteInvocationException {
    public OffloadFailedException(String targetUrl, boolean gatewayTimeout, String message) {
        super(targetUrl, gatewayTimeout, message);
    }

    public OffloadFailedException(String targetUrl, int statusCode, String retryAfter, String message) {
        super(targetUrl, statusCode, retryAfter, message);
    }
}
