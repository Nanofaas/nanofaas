package it.unimib.datai.nanofaas.controlplane.api;

import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaStatus;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionService;
import it.unimib.datai.nanofaas.controlplane.service.InvocationService;
import it.unimib.datai.nanofaas.controlplane.service.RateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webflux.test.autoconfigure.WebFluxTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.Optional;

import static org.mockito.Mockito.*;

@WebFluxTest(controllers = {ReplicaController.class, InvocationController.class})
@Import({GlobalExceptionHandler.class, RateLimiter.class})
class FunctionControllerReplicaTest {

    @Autowired
    private WebTestClient webClient;

    @MockitoBean
    private FunctionService functionService;

    @MockitoBean
    private InvocationService invocationService;

    @Test
    void getReplicas_returnsDesiredAndReadyCounts() {
        when(functionService.getReplicaStatus("echo"))
                .thenReturn(Optional.of(new ReplicaStatus(5, 3)));

        webClient.get()
                .uri("/v1/functions/echo/replicas")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.name").isEqualTo("echo")
                .jsonPath("$.desiredReplicas").isEqualTo(5)
                .jsonPath("$.readyReplicas").isEqualTo(3);

        verify(functionService).getReplicaStatus("echo");
    }

    @Test
    void getReplicas_returns404WhenFunctionNotFound() {
        when(functionService.getReplicaStatus("nonexistent")).thenReturn(Optional.empty());

        webClient.get()
                .uri("/v1/functions/nonexistent/replicas")
                .exchange()
                .expectStatus().isNotFound().expectHeader().contentType(MediaType.APPLICATION_JSON)
                .expectBody().jsonPath("$.error").isEqualTo("FUNCTION_NOT_FOUND")
                .jsonPath("$.message").isEqualTo("Function not found");
    }

    @Test
    void getReplicas_returns400WhenNotDeploymentMode() {
        when(functionService.getReplicaStatus("echo"))
                .thenThrow(new IllegalArgumentException("Function 'echo' is not in DEPLOYMENT mode"));

        webClient.get()
                .uri("/v1/functions/echo/replicas")
                .exchange()
                .expectStatus().isBadRequest().expectHeader().contentType(MediaType.APPLICATION_JSON)
                .expectBody().jsonPath("$.error").isEqualTo("BAD_REQUEST")
                .jsonPath("$.message").isEqualTo("Function 'echo' is not in DEPLOYMENT mode");
    }

    @Test
    void setReplicas_returns200WithCorrectBody() {
        when(functionService.setReplicas("echo", 5)).thenReturn(Optional.of(5));

        webClient.put()
                .uri("/v1/functions/echo/replicas")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ReplicaRequest(5))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.function").isEqualTo("echo")
                .jsonPath("$.replicas").isEqualTo(5);

        verify(functionService).setReplicas("echo", 5);
    }

    @Test
    void setReplicas_returns404WhenFunctionNotFound() {
        when(functionService.setReplicas("nonexistent", 3)).thenReturn(Optional.empty());

        webClient.put()
                .uri("/v1/functions/nonexistent/replicas")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ReplicaRequest(3))
                .exchange()
                .expectStatus().isNotFound().expectHeader().contentType(MediaType.APPLICATION_JSON)
                .expectBody().jsonPath("$.error").isEqualTo("FUNCTION_NOT_FOUND")
                .jsonPath("$.message").isEqualTo("Function not found");
    }

    @Test
    void setReplicas_returns400WhenNotDeploymentMode() {
        when(functionService.setReplicas("echo", 3))
                .thenThrow(new IllegalArgumentException("Function 'echo' is not in DEPLOYMENT mode"));

        webClient.put()
                .uri("/v1/functions/echo/replicas")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ReplicaRequest(3))
                .exchange()
                .expectStatus().isBadRequest().expectHeader().contentType(MediaType.APPLICATION_JSON)
                .expectBody().jsonPath("$.error").isEqualTo("BAD_REQUEST")
                .jsonPath("$.message").isEqualTo("Function 'echo' is not in DEPLOYMENT mode");
    }

    @Test
    void setReplicas_allowsZeroReplicas() {
        when(functionService.setReplicas("echo", 0)).thenReturn(Optional.of(0));

        webClient.put()
                .uri("/v1/functions/echo/replicas")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ReplicaRequest(0))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.replicas").isEqualTo(0);
    }
    @Test
    void setReplicas_illegalState_returns503WithMessage() {
        when(functionService.setReplicas("echo", 3))
                .thenThrow(new IllegalStateException("Scaler unavailable"));

        webClient.put()
                .uri("/v1/functions/echo/replicas")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ReplicaRequest(3))
                .exchange()
                .expectStatus().isEqualTo(503)
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectBody()
                .jsonPath("$.error").isEqualTo("SERVICE_UNAVAILABLE")
                .jsonPath("$.message").isEqualTo("Scaler unavailable");
    }

    @Test
    void ownedReplicaControlReturnsConflictForManualScaling() {
        when(functionService.setReplicas("echo",2)).thenThrow(new it.unimib.datai.nanofaas.controlplaneapi.registry.ReplicaOwnershipException("echo"));
        webClient.put().uri("/v1/functions/echo/replicas").bodyValue(java.util.Map.of("replicas",2)).exchange().expectStatus().isEqualTo(409).expectBody().jsonPath("$.error").isEqualTo("REPLICA_CONTROL_OWNED");
    }

    @Test
    void replicaOperationsLeaveTheEventLoop() {
        var threads = new java.util.concurrent.ConcurrentHashMap<String, String>();
        org.mockito.stubbing.Answer<Object> record = call -> {
            threads.put(call.getMethod().getName(), Thread.currentThread().getName());
            return Optional.empty();
        };
        when(functionService.setReplicas(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt())).thenAnswer(record);
        when(functionService.getReplicaStatus(org.mockito.ArgumentMatchers.anyString())).thenAnswer(record);
        webClient.put().uri("/v1/functions/fn/replicas").contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .bodyValue("{\"replicas\":2}").exchange().expectStatus().isNotFound();
        webClient.get().uri("/v1/functions/fn/replicas").exchange().expectStatus().isNotFound();
        org.assertj.core.api.Assertions.assertThat(threads.keySet())
                .containsExactlyInAnyOrder("setReplicas", "getReplicaStatus");
        org.assertj.core.api.Assertions.assertThat(threads.values())
                .allSatisfy(thread -> org.assertj.core.api.Assertions.assertThat(thread).startsWith("boundedElastic"));
    }
}
