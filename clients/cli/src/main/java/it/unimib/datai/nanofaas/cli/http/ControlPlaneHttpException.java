package it.unimib.datai.nanofaas.cli.http;

import java.net.http.HttpHeaders;
import java.util.Optional;

public class ControlPlaneHttpException extends RuntimeException {
    private final HttpHeaders headers;
    private final int status;
    private final String body;

    // Used for transport errors (connection refused, timeout, DNS errors, etc.).
    public ControlPlaneHttpException(int status, String message, Throwable cause) {
        super(message, cause);
        this.status = status;
        this.body = "";
        this.headers = null;
    }

    // Used for HTTP responses with an error status code.
    public ControlPlaneHttpException(int status, String message, String body) {
        this(status, message, body, null);
    }

    ControlPlaneHttpException(int status, String message, String body, HttpHeaders headers) {
        super(message + (body == null || body.isBlank() ? "" : ": " + body));
        this.status = status;
        this.body = body;
        this.headers = headers;
    }

    public Optional<String> header(String name) {
        return headers == null ? Optional.empty() : headers.firstValue(name);
    }

    public int getStatus() {
        return status;
    }

    public String getBody() {
        return body;
    }
}
