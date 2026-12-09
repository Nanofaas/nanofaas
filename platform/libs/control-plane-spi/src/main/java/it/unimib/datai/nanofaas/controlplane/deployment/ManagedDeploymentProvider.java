package it.unimib.datai.nanofaas.controlplane.deployment;

import it.unimib.datai.nanofaas.common.model.FunctionSpec;

import java.util.Map;

public interface ManagedDeploymentProvider {
    /** Called under the coordinator lifecycle/generation fence; the provider fences its replica set. */
    default ManagedTargetResolution acquireInvocationTarget(
            String functionName, Map<String, String> deploymentObjects,
            String executionId, String dispatchAttempt) {
        return ManagedTargetResolution.UNSUPPORTED;
    }

    String backendId();

    boolean isAvailable();

    boolean supports(FunctionSpec spec);

    ProvisionResult provision(FunctionSpec spec);

    /**
     * Restores persisted functions without destroying healthy resources: the
     * backend must reconcile its resources toward the persisted names and
     * replica target, creating only what is missing and leaving existing
     * objects untouched. The one allowed exception is an object whose immutable
     * shape no longer matches what the backend creates (the Kubernetes backend
     * recreates a function Service that is not headless). It must never delegate
     * to {@link #provision(FunctionSpec)}.
     */
    ProvisionResult reconcile(FunctionSpec spec,
                              int desiredReplicas,
                              Map<String, String> deploymentObjects);

    /**
     * Applies a changed spec to an already-provisioned function. Registration hands the backend a
     * spec once; a later {@code PATCH} of the function's tuning (timeout, concurrency) must reach
     * whatever the backend derived from it, or the deployment keeps enforcing the values it was
     * born with. Ignored for a name this backend does not hold.
     *
     * <p>The default is a no-op: a backend that reads the spec fresh on every dispatch has nothing
     * cached to refresh. Backends that snapshot it — the container-local proxy derives its
     * single-hop timeout and admission bound from it — must override.
     */
    default void updateSpec(FunctionSpec spec) {
        // Nothing derived from the spec is held between calls.
    }

    /**
     * Removes every resource this backend owns for the function, attempting all of them even when
     * one removal fails.
     *
     * <p>A backend that could not remove everything must say so with a
     * {@link PartialDeprovisionException} naming what is left. That is the control plane's signal
     * that resources were really lost from its reach, so the removal is held in pending removal
     * instead of being presented as rolled back. Any other exception means the removal failed
     * without the backend giving up ownership of anything the caller still needs, and the caller
     * may restore the function.
     *
     * <p>A second call for the same name resumes the cleanup idempotently, including after a
     * restart, where the backend rediscovers its resources from their own metadata rather than from
     * process-local state.
     */
    void deprovision(String functionName);

    /**
     * Checks, before {@link #deprovision}, that the deployment objects persisted with the
     * registration name the resources this backend's current configuration addresses. Deprovision
     * derives its targets from the function name and the configuration, so after a configuration
     * change (another namespace, say) it would remove a same-named deployment that this record
     * never owned. A mismatch must throw, which keeps the record for recovery under the
     * configuration that matches it; an empty map (a record from before objects were persisted)
     * has nothing to compare and passes.
     */
    default void verifyDeploymentObjects(String functionName, Map<String, String> deploymentObjects) {
        // Nothing this backend derives depends on its configuration.
    }

    /** True only for deployments enforcing one physical handler per replica with positive release proof. */
    default boolean supportsPhysicalReplicaControl(String functionName) { return false; }

    default boolean supportsEpochReplicaControl(String functionName) { return false; }

    /** Closes future admission without releasing occupied physical execution. */
    default java.util.Optional<ReplicaAdmissionToken> pauseReplicaAdmission(String functionName) {
        return java.util.Optional.empty();
    }

    /** Admission-only rotation for unchanged allocations; occupied slots remain owned. */
    default boolean resumeRetainedReplicas(String functionName, ReplicaAdmissionToken token, String admissionEpoch) {
        return false;
    }

    void setReplicas(String functionName, int replicas);

    int getReadyReplicas(String functionName);

    default ReplicaStatus getReplicaStatus(String functionName) {
        int readyReplicas = getReadyReplicas(functionName);
        return new ReplicaStatus(readyReplicas, readyReplicas);
    }
}
