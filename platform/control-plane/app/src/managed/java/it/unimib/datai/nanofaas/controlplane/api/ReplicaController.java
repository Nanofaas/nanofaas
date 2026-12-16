package it.unimib.datai.nanofaas.controlplane.api;

import it.unimib.datai.nanofaas.controlplane.registry.FunctionService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import static it.unimib.datai.nanofaas.controlplane.api.FunctionController.blocking;
import static it.unimib.datai.nanofaas.controlplane.api.FunctionController.notFound;

@RestController
@RequestMapping("/v1/functions")
@Validated
// ResponseEntity<Object> hides the response records from native AOT inference.
@RegisterReflectionForBinding({ReplicaResponse.class, ReplicaStatusResponse.class})
public class ReplicaController {
    private final FunctionService functionService;

    public ReplicaController(FunctionService functionService) {
        this.functionService = functionService;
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
}
