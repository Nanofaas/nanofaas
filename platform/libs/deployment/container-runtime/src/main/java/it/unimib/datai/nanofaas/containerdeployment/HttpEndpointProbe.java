package it.unimib.datai.nanofaas.containerdeployment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

public final class HttpEndpointProbe implements EndpointProbe {

    private final HttpClient httpClient;

    public HttpEndpointProbe() {
        this(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build());
    }

    HttpEndpointProbe(HttpClient httpClient) {
        this.httpClient = httpClient;
    }

    @Override
    public void awaitReady(String baseUrl, Duration timeout, Duration pollInterval) {
        long timeoutNanos = timeout.toNanos();
        long startedNanos = System.nanoTime();
        while (System.nanoTime() - startedNanos < timeoutNanos) {
            if (isReady(baseUrl)) {
                return;
            }
            try {
                Thread.sleep(Math.max(1L, pollInterval.toMillis()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for endpoint readiness", e);
            }
        }
        throw new IllegalStateException("Timed out waiting for container endpoint to become ready: " + baseUrl);
    }

    @Override
    public boolean isReady(String baseUrl) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/health"))
                    .timeout(Duration.ofSeconds(2))
                    .GET()
                    .build();
            HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode() >= 200 && response.statusCode() < 300;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception _) {
            return false;
        }
    }
}
