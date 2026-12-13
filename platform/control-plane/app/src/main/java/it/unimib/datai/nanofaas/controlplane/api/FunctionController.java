package it.unimib.datai.nanofaas.controlplane.api;

import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionService;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionUpdateRequest;
import it.unimib.datai.nanofaas.controlplaneapi.registry.ReplicaOwnershipException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import org.springframework.web.bind.annotation.*;

import java.util.Collection;
import java.util.concurrent.Callable;

@RestController
@RequestMapping("/v1/functions")
@Validated
// ResponseEntity<Object> hides these bodies from AOT's return-type inference, so a native image
// had no metadata for them: GET /{name}/replicas answered 500 with "Record components not
// available for record class ReplicaStatusResponse". FunctionResponse is listed too, rather than
// relying on list() and get() happening to declare it.
@RegisterReflectionForBinding({FunctionResponse.class, ReplicaResponse.class, ReplicaStatusResponse.class})
public class FunctionController {
    private final FunctionService functionService;

    public FunctionController(FunctionService functionService) {
        this.functionService = functionService;
    }

    @GetMapping
    public Collection<FunctionResponse> list() {
        return functionService.listRegistered().stream()
                .map(FunctionResponse::from)
                .toList();
    }

    @PostMapping
    public Mono<ResponseEntity<Object>> register(@Valid @RequestBody FunctionSpec spec) {
        return blocking(() -> functionService.register(spec)
                .map(registered -> ResponseEntity.status(HttpStatus.CREATED).<Object>body(FunctionResponse.from(registered)))
                .orElse(ResponseEntity.status(HttpStatus.CONFLICT).body(ApiErrorResponses.body(
                        "FUNCTION_ALREADY_EXISTS", "Function already exists"))));
    }

    @GetMapping("/{name}")
    public ResponseEntity<Object> get(
            @PathVariable @NotBlank(message = "Function name is required") String name) {
        return functionService.getRegistered(name)
                .map(FunctionResponse::from)
                .map(response -> ResponseEntity.<Object>ok(response))
                .orElse(notFound());
    }

    @PatchMapping("/{name}")
    public Mono<ResponseEntity<Object>> update(
            @PathVariable @NotBlank(message = "Function name is required") String name,
            @Valid @RequestBody FunctionUpdateRequest request) {
        return blocking(() -> functionService.update(name, request)
                .map(updated -> ResponseEntity.ok().<Object>body(FunctionResponse.from(updated)))
                .orElse(notFound()));
    }

    @PutMapping("/{name}/replicas")
    public Mono<ResponseEntity<Object>> setReplicas(
            @PathVariable @NotBlank(message = "Function name is required") String name,
            @Valid @RequestBody ReplicaRequest request) {
        return blocking(() -> functionService.setReplicas(name, request.replicas())
                .map(replicas -> ResponseEntity.ok().<Object>body(new ReplicaResponse(name, replicas)))
                .orElse(notFound()));
    }

    @GetMapping("/{name}/replicas")
    public Mono<ResponseEntity<Object>> getReplicas(
            @PathVariable @NotBlank(message = "Function name is required") String name) {
        return blocking(() -> functionService.getReplicaStatus(name)
                .map(status -> ResponseEntity.ok().<Object>body(new ReplicaStatusResponse(
                        name, status.desiredReplicas(), status.readyReplicas())))
                .orElse(notFound()));
    }

    @DeleteMapping("/{name}")
    public Mono<ResponseEntity<Object>> delete(
            @PathVariable @NotBlank(message = "Function name is required") String name) {
        return blocking(() -> functionService.remove(name)
                .map(removed -> ResponseEntity.noContent().build())
                .orElse(notFound()));
    }

    private static ResponseEntity<Object> notFound() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(
                ApiErrorResponses.body("FUNCTION_NOT_FOUND", "Function not found"));
    }

    /**
     * Lifecycle operations block for as long as the provider takes to start, probe or drain
     * replicas - seconds. A controller method returning a plain value runs on the Netty event
     * loop, where that stalls every invocation sharing the loop.
     */
    private static Mono<ResponseEntity<Object>> blocking(Callable<ResponseEntity<Object>> work) {
        return Mono.fromCallable(work).subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(IllegalArgumentException.class, ex -> refused(HttpStatus.BAD_REQUEST, "BAD_REQUEST", ex))
                .onErrorResume(ReplicaOwnershipException.class, ex -> refused(HttpStatus.CONFLICT, "REPLICA_CONTROL_OWNED", ex))
                // Restoring the catalog, an unwritable catalog, a missing or unavailable backend.
                .onErrorResume(IllegalStateException.class, ex -> refused(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", ex));
    }

    /**
     * One mapping for every lifecycle call, matched on the thrown type only: anything else, such
     * as a pending removal, reaches {@link GlobalExceptionHandler}.
     */
    private static Mono<ResponseEntity<Object>> refused(HttpStatus status, String code, RuntimeException ex) {
        return Mono.just(ResponseEntity.status(status).body(ApiErrorResponses.body(code, ex.getMessage())));
    }
}
