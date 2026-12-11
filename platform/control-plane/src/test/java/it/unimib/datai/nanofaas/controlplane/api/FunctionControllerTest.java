package it.unimib.datai.nanofaas.controlplane.api;

import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.ScalingConfig;
import it.unimib.datai.nanofaas.common.model.ScalingStrategy;
import it.unimib.datai.nanofaas.common.model.ScalingMetric;
import it.unimib.datai.nanofaas.common.model.ConcurrencyControlConfig;
import it.unimib.datai.nanofaas.common.model.ConcurrencyControlMode;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionService;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionUpdateRequest;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import it.unimib.datai.nanofaas.controlplaneapi.registry.DeploymentMetadata;
import it.unimib.datai.nanofaas.controlplane.service.RateLimiter;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webflux.test.autoconfigure.WebFluxTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;

@WebFluxTest(controllers = FunctionController.class)
@Import({GlobalExceptionHandler.class, RateLimiter.class})
class FunctionControllerTest {

    @Autowired
    private WebTestClient webClient;

    @MockitoBean
    private FunctionService functionService;

    /**
     * Registering, scaling and removing a function start and drain containers: seconds of blocking
     * work. On a Netty event loop that stalls every invocation sharing the loop.
     */
    @Test
    void lifecycleOperationsLeaveTheEventLoop() {
        var threads = new java.util.concurrent.ConcurrentHashMap<String, String>();
        org.mockito.stubbing.Answer<Object> record = call -> {
            threads.put(call.getMethod().getName(), Thread.currentThread().getName());
            return java.util.Optional.empty();
        };
        when(functionService.register(org.mockito.ArgumentMatchers.any())).thenAnswer(record);
        when(functionService.update(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any())).thenAnswer(record);
        when(functionService.setReplicas(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt())).thenAnswer(record);
        when(functionService.getReplicaStatus(org.mockito.ArgumentMatchers.anyString())).thenAnswer(record);
        when(functionService.remove(org.mockito.ArgumentMatchers.anyString())).thenAnswer(record);

        webClient.post().uri("/v1/functions").contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .bodyValue("{\"name\":\"fn\",\"image\":\"img\"}").exchange().expectStatus().isEqualTo(409);
        webClient.patch().uri("/v1/functions/fn").contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .bodyValue("{\"concurrency\":2}").exchange().expectStatus().isNotFound();
        webClient.put().uri("/v1/functions/fn/replicas").contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .bodyValue("{\"replicas\":2}").exchange().expectStatus().isNotFound();
        webClient.get().uri("/v1/functions/fn/replicas").exchange().expectStatus().isNotFound();
        webClient.delete().uri("/v1/functions/fn").exchange().expectStatus().isNotFound();

        org.assertj.core.api.Assertions.assertThat(threads.keySet())
                .containsExactlyInAnyOrder("register", "update", "setReplicas", "getReplicaStatus", "remove");
        org.assertj.core.api.Assertions.assertThat(threads.values())
                .allSatisfy(thread -> org.assertj.core.api.Assertions.assertThat(thread).startsWith("boundedElastic"));
    }

    @Test
    void list_returnsRegisteredFunctions() {
        when(functionService.listRegistered()).thenReturn(List.of(
                registered("echo", ExecutionMode.DEPLOYMENT, ExecutionMode.DEPLOYMENT, "k8s", null),
                registered("sum", ExecutionMode.LOCAL, ExecutionMode.LOCAL, null, null)
        ));

        webClient.get()
                .uri("/v1/functions")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$[0].name").isEqualTo("echo")
                .jsonPath("$[0].requestedExecutionMode").isEqualTo("DEPLOYMENT")
                .jsonPath("$[0].effectiveExecutionMode").isEqualTo("DEPLOYMENT")
                .jsonPath("$[0].deploymentBackend").isEqualTo("k8s")
                .jsonPath("$[1].name").isEqualTo("sum")
                .jsonPath("$[1].requestedExecutionMode").isEqualTo("LOCAL");
    }

    @Test
    void register_conflict_returns409() {
        FunctionSpec request = spec("echo");
        when(functionService.register(any())).thenReturn(Optional.empty());

        webClient.post()
                .uri("/v1/functions")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isEqualTo(409)
                .expectBody().jsonPath("$.error").isEqualTo("FUNCTION_ALREADY_EXISTS");
    }

    @Test
    void register_successDoesNotDependOnSubsequentRegistryLookup() {
        FunctionSpec request = spec("echo");
        when(functionService.register(any())).thenReturn(Optional.of(
                registered("echo", ExecutionMode.DEPLOYMENT, ExecutionMode.DEPLOYMENT, "k8s", null)
        ));

        webClient.post()
                .uri("/v1/functions")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isCreated();

        verify(functionService, never()).getRegistered("echo");
    }

    @Test
    void get_missingFunction_returns404() {
        when(functionService.getRegistered("missing")).thenReturn(Optional.empty());

        webClient.get()
                .uri("/v1/functions/missing")
                .exchange()
                .expectStatus().isNotFound()
                .expectBody().jsonPath("$.error").isEqualTo("FUNCTION_NOT_FOUND");
    }

    @Test
    void delete_missingFunction_returns404() {
        when(functionService.remove("missing")).thenReturn(Optional.empty());

        webClient.delete()
                .uri("/v1/functions/missing")
                .exchange()
                .expectStatus().isNotFound()
                .expectBody().jsonPath("$.error").isEqualTo("FUNCTION_NOT_FOUND");
    }

    @Test
    void delete_existingFunction_returns204() {
        when(functionService.remove("echo")).thenReturn(Optional.of(spec("echo")));

        webClient.delete()
                .uri("/v1/functions/echo")
                .exchange()
                .expectStatus().isNoContent();
    }

    /**
     * While the catalog is restored, or when it cannot be written, every lifecycle call is refused
     * the same way: POST and PUT replicas answered 503, PATCH and DELETE fell through to a 500.
     */
    @Test
    void patchAndDelete_illegalState_return503LikeTheOtherLifecycleCalls() {
        IllegalStateException restoring = new IllegalStateException("Control plane is still restoring the function catalog");
        when(functionService.update(eq("echo"), any())).thenThrow(restoring);
        when(functionService.remove("echo")).thenThrow(restoring);

        webClient.patch().uri("/v1/functions/echo").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"concurrency\":2}").exchange()
                .expectStatus().isEqualTo(503)
                .expectBody().jsonPath("$.error").isEqualTo("SERVICE_UNAVAILABLE")
                .jsonPath("$.message").isEqualTo(restoring.getMessage());
        webClient.delete().uri("/v1/functions/echo").exchange()
                .expectStatus().isEqualTo(503)
                .expectBody().jsonPath("$.error").isEqualTo("SERVICE_UNAVAILABLE")
                .jsonPath("$.message").isEqualTo(restoring.getMessage());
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
    void register_withConcurrencyControl_returnsMetadataResponse() {
        FunctionSpec resolved = new FunctionSpec(
                "echo",
                "ghcr.io/example/echo:v2",
                null,
                Map.of(),
                null,
                1000,
                12,
                10,
                3,
                "http://fn-echo.default.svc:8080/invoke",
                ExecutionMode.DEPLOYMENT,
                null,
                null,
                new ScalingConfig(
                        ScalingStrategy.INTERNAL,
                        1,
                        4,
                        List.of(new ScalingMetric("queue_depth", "5", null)),
                        new ConcurrencyControlConfig(
                                ConcurrencyControlMode.ADAPTIVE_PER_POD,
                                3,
                                1,
                                6,
                                20000L,
                                45000L,
                                0.85,
                                0.35
                        )
                )
        );
        when(functionService.register(any())).thenReturn(Optional.of(new RegisteredFunction(
                resolved,
                new DeploymentMetadata(
                        ExecutionMode.DEPLOYMENT,
                        ExecutionMode.DEPLOYMENT,
                        "k8s",
                        null
                )
        )));

        String payload = """
                {
                  "name": "echo",
                  "image": "ghcr.io/example/echo:v2",
                  "executionMode": "DEPLOYMENT",
                  "concurrency": 12,
                  "queueSize": 10,
                  "maxRetries": 3,
                  "scalingConfig": {
                    "strategy": "INTERNAL",
                    "minReplicas": 1,
                    "maxReplicas": 4,
                    "metrics": [
                      { "type": "queue_depth", "target": "5" }
                    ],
                    "concurrencyControl": {
                      "mode": "ADAPTIVE_PER_POD",
                      "targetInFlightPerPod": 3,
                      "minTargetInFlightPerPod": 1,
                      "maxTargetInFlightPerPod": 6,
                      "upscaleCooldownMs": 20000,
                      "downscaleCooldownMs": 45000,
                      "highLoadThreshold": 0.85,
                      "lowLoadThreshold": 0.35
                    }
                  }
                }
                """;

        webClient.post()
                .uri("/v1/functions")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(payload)
                .exchange()
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.name").isEqualTo("echo")
                .jsonPath("$.requestedExecutionMode").isEqualTo("DEPLOYMENT")
                .jsonPath("$.effectiveExecutionMode").isEqualTo("DEPLOYMENT")
                .jsonPath("$.deploymentBackend").isEqualTo("k8s")
                .jsonPath("$.scalingConfig.concurrencyControl.mode").isEqualTo("ADAPTIVE_PER_POD")
                .jsonPath("$.scalingConfig.concurrencyControl.targetInFlightPerPod").isEqualTo(3)
                .jsonPath("$.scalingConfig.concurrencyControl.minTargetInFlightPerPod").isEqualTo(1)
                .jsonPath("$.scalingConfig.concurrencyControl.maxTargetInFlightPerPod").isEqualTo(6);
    }

    @Test
    void register_providerSelectionFailure_returns503WithMessage() {
        when(functionService.register(any())).thenThrow(new IllegalStateException("No managed deployment provider available"));

        webClient.post()
                .uri("/v1/functions")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(spec("echo"))
                .exchange()
                .expectStatus().isEqualTo(503)
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectBody()
                .jsonPath("$.error").isEqualTo("SERVICE_UNAVAILABLE")
                .jsonPath("$.message").isEqualTo("No managed deployment provider available");
    }

    @Test
    void register_invalidScalingBounds_returns400WithMessage() {
        when(functionService.register(any())).thenThrow(new IllegalArgumentException("maxReplicas must be >= 1"));

        webClient.post()
                .uri("/v1/functions")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(spec("echo"))
                .exchange()
                .expectStatus().isBadRequest()
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectBody()
                .jsonPath("$.error").isEqualTo("BAD_REQUEST")
                .jsonPath("$.message").isEqualTo("maxReplicas must be >= 1");
    }

    @Test
    void get_existingFunction_returnsFunctionResponse() {
        RegisteredFunction registered = registered(
                "echo",
                ExecutionMode.DEPLOYMENT,
                ExecutionMode.EXTERNAL,
                null,
                "No managed deployment provider available for function 'echo'"
        );
        when(functionService.getRegistered("echo")).thenReturn(Optional.of(registered));

        webClient.get()
                .uri("/v1/functions/echo")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.name").isEqualTo("echo")
                .jsonPath("$.requestedExecutionMode").isEqualTo("DEPLOYMENT")
                .jsonPath("$.effectiveExecutionMode").isEqualTo("EXTERNAL")
                .jsonPath("$.degradationReason").exists();
    }

    private FunctionSpec spec(String name) {
        return new FunctionSpec(
                name,
                "ghcr.io/example/" + name + ":v1",
                null,
                Map.of(),
                null,
                1000,
                1,
                10,
                3,
                null,
                ExecutionMode.DEPLOYMENT,
                null,
                null,
                null
        );
    }

    @Test
    void update_returnsUpdatedFunction() {
        when(functionService.update(eq("echo"), any())).thenReturn(Optional.of(
                registered("echo", ExecutionMode.DEPLOYMENT, ExecutionMode.DEPLOYMENT, "k8s", null)));

        webClient.patch()
                .uri("/v1/functions/echo")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        {"concurrency": 16}
                        """)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.name").isEqualTo("echo");

        ArgumentCaptor<FunctionUpdateRequest> captor = ArgumentCaptor.forClass(FunctionUpdateRequest.class);
        verify(functionService).update(eq("echo"), captor.capture());
        org.assertj.core.api.Assertions.assertThat(captor.getValue().concurrency()).isEqualTo(16);
    }

    @Test
    void update_missingFunction_returns404() {
        when(functionService.update(eq("echo"), any())).thenReturn(Optional.empty());

        webClient.patch()
                .uri("/v1/functions/echo")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        {"concurrency": 16}
                        """)
                .exchange()
                .expectStatus().isNotFound()
                .expectBody().jsonPath("$.error").isEqualTo("FUNCTION_NOT_FOUND");
    }

    @Test
    void update_immutableField_returns400InsteadOfSilentlyIgnoringIt() {
        webClient.patch()
                .uri("/v1/functions/echo")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        {"image": "ghcr.io/example/echo:v2"}
                        """)
                .exchange()
                .expectStatus().isBadRequest();

        verify(functionService, never()).update(any(), any());
    }

    @Test
    void update_invalidConcurrency_returns400() {
        webClient.patch()
                .uri("/v1/functions/echo")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        {"concurrency": 0}
                        """)
                .exchange()
                .expectStatus().isBadRequest();

        verify(functionService, never()).update(any(), any());
    }

    private RegisteredFunction registered(String name,
                                          ExecutionMode requested,
                                          ExecutionMode effective,
                                          String backend,
                                          String degradationReason) {
        FunctionSpec spec = new FunctionSpec(
                name,
                "ghcr.io/example/" + name + ":v1",
                null,
                Map.of(),
                null,
                1000,
                1,
                10,
                3,
                effective == ExecutionMode.LOCAL ? null : "http://" + name + ":8080/invoke",
                effective,
                null,
                null,
                null
        );
        return new RegisteredFunction(
                spec,
                new DeploymentMetadata(requested, effective, backend, degradationReason)
        );
    }    @Test void ownedReplicaControlReturnsConflictForManualScalingAndPatch() {
        when(functionService.setReplicas("echo",2)).thenThrow(new it.unimib.datai.nanofaas.controlplaneapi.registry.ReplicaOwnershipException("echo"));
        webClient.put().uri("/v1/functions/echo/replicas").bodyValue(java.util.Map.of("replicas",2)).exchange().expectStatus().isEqualTo(409).expectBody().jsonPath("$.error").isEqualTo("REPLICA_CONTROL_OWNED");
        when(functionService.update(org.mockito.ArgumentMatchers.eq("echo"),org.mockito.ArgumentMatchers.any())).thenThrow(new it.unimib.datai.nanofaas.controlplaneapi.registry.ReplicaOwnershipException("echo"));
        webClient.patch().uri("/v1/functions/echo").bodyValue(java.util.Map.of("concurrency",2)).exchange().expectStatus().isEqualTo(409);
    }

    /** RFC 9110 §15.5.6: a 405 lists the supported methods in Allow, next to the usual JSON error. */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"PUT,/v1/functions,POST GET", "POST,/v1/functions/missing,GET PATCH DELETE"})
    void unsupportedMethodOnAMappedRouteListsTheAllowedMethods(String method, String path, String allowed) {
        webClient.method(org.springframework.http.HttpMethod.valueOf(method)).uri(path).exchange()
                .expectStatus().isEqualTo(405)
                .expectHeader().value("Allow", allow -> {
                    for (String expected : allowed.split(" ")) {
                        org.assertj.core.api.Assertions.assertThat(allow).contains(expected);
                    }
                })
                .expectBody().jsonPath("$.error").isEqualTo("METHOD_NOT_ALLOWED");
    }
}
