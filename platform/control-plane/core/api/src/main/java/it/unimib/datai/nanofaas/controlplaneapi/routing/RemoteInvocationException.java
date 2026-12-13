package it.unimib.datai.nanofaas.controlplaneapi.routing;

/** Remote transport failure, distinct from an error returned by the invoked function. */
public class RemoteInvocationException extends RuntimeException {
    private final String targetUrl;
    private final int statusCode;
    private final String retryAfter;

    public RemoteInvocationException(String targetUrl, boolean gatewayTimeout, String message) {
        this(targetUrl, gatewayTimeout ? 504 : 502, null, message);
    }

    public RemoteInvocationException(String targetUrl, int statusCode, String retryAfter, String message) {
        super(message);
        this.targetUrl = targetUrl;
        this.statusCode = switch (statusCode) {
            case 429, 503, 504 -> statusCode;
            default -> 502;
        };
        this.retryAfter = retryAfter;
    }

    public int statusCode() { return statusCode; }
    public String retryAfter() { return retryAfter; }
    public String targetUrl() { return targetUrl; }
    public boolean gatewayTimeout() { return statusCode == 504; }
}
