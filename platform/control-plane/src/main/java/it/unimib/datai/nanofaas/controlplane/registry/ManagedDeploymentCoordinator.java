package it.unimib.datai.nanofaas.controlplane.registry;

import it.unimib.datai.nanofaas.controlplaneapi.registry.ManagedReplicaControl;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import it.unimib.datai.nanofaas.controlplaneapi.registry.ReplicaControlLease;
import it.unimib.datai.nanofaas.controlplaneapi.registry.ReplicaOwnershipException;
import it.unimib.datai.nanofaas.controlplaneapi.registry.ReplicaQuiesceToken;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.executionruntimeapi.DispatchOwnership;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.executionruntimeapi.FunctionGeneration;
import it.unimib.datai.nanofaas.controlplane.deployment.DeploymentProviderResolver;
import it.unimib.datai.nanofaas.deploymentproviderapi.ManagedDeploymentProvider;
import it.unimib.datai.nanofaas.controlplaneapi.deployment.ManagedDeploymentTarget;
import it.unimib.datai.nanofaas.deploymentproviderapi.ManagedInvocationTarget;
import it.unimib.datai.nanofaas.deploymentproviderapi.ManagedTargetResolution;
import it.unimib.datai.nanofaas.controlplaneapi.deployment.ReplicaObservation;
import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaStatus;
import it.unimib.datai.nanofaas.controlplane.deployment.ReplicaStatusSnapshot;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Single persistence point for a managed deployment's replica target: it durably commits the new
 * {@code desiredReplicas} to the {@link FunctionRegistry} before applying the change through the
 * backend provider, and serializes every caller (manual scaling, the autoscaler, and the deployment
 * wake-up gate) on the shared per-function lock.
 *
 * <p>Replica-status reads go through a {@link ReplicaStatusSnapshot} shared by every consumer, so
 * the autoscaler, the governor and any other periodic reader hit the provider at most once per TTL
 * window. Periodic readers use {@link #observeReplicaStatus}, which never blocks on the provider and
 * distinguishes a fresh reading from a stale one from none at all; wake-up and lifecycle paths force
 * a fresh read through {@link #getFreshReplicaStatus}.</p>
 *
 * <p>A control loop may take exclusive replica control of a function through a lease
 * ({@link ReplicaLeases}); while one is held, every other replica writer is refused.</p>
 */
public final class ManagedDeploymentCoordinator implements ManagedReplicaControl {

    private final DeploymentProviderResolver deploymentProviderResolver;
    private final FunctionRegistry registry;
    private final FunctionOperationLocks locks;
    private final FunctionCapacityRegistry generations;
    private final ReplicaStatusSnapshot snapshot;
    private final ReplicaLeases leases;

    /**
     * The generations are the application's capacity registry, their one authority; the snapshot is
     * the context's, which closes it.
     */
    @Autowired
    public ManagedDeploymentCoordinator(DeploymentProviderResolver deploymentProviderResolver,
                                        FunctionRegistry registry,
                                        FunctionOperationLocks locks,
                                        FunctionCapacityRegistry generations,
                                        ReplicaStatusSnapshot snapshot) {
        this(deploymentProviderResolver, registry, locks, generations, snapshot, System::nanoTime);
    }

    /** {@code nanoTime} is the clock replica leases expire on. */
    public ManagedDeploymentCoordinator(DeploymentProviderResolver deploymentProviderResolver,
                                        FunctionRegistry registry,
                                        FunctionOperationLocks locks,
                                        FunctionCapacityRegistry generations,
                                        ReplicaStatusSnapshot snapshot,
                                        LongSupplier nanoTime) {
        this.deploymentProviderResolver = deploymentProviderResolver;
        this.registry = registry;
        this.locks = locks;
        this.generations = generations;
        this.snapshot = snapshot;
        this.leases = new ReplicaLeases(generations, nanoTime);
    }

    /**
     * Reserves a replica for one dispatch of {@code task}.
     *
     * <p>Deliberately outside the per-function operation lock: that lock is held across provider
     * scaling (container start, readiness, drain), and markDispatched runs on a Netty event loop.
     * The generation and lease are re-read at markDispatched; the provider's own target refuses a
     * replica that started draining or closed in between.</p>
     */
    public ManagedTargetResolution acquireInvocationTarget(InvocationTask task) {
        if (task.functionSpec().executionMode() != ExecutionMode.DEPLOYMENT) {
            return ManagedTargetResolution.UNSUPPORTED;
        }
        DispatchOwnership ownership = task.dispatchLease();
        if (!ownsActiveGeneration(ownership, task.functionName())) {
            return ManagedTargetResolution.UNAVAILABLE;
        }
        RegisteredFunction function = registry.getRegistered(task.functionName()).orElse(null);
        ManagedDeploymentTarget target = function == null ? null : function.managedDeploymentTarget().orElse(null);
        if (target == null) {
            return ManagedTargetResolution.UNAVAILABLE;
        }
        registry.applicationState().requireAvailable(task.functionName());
        ManagedTargetResolution resolution = requireProvider(target).acquireInvocationTarget(function.name(),
                function.deploymentMetadata().deploymentObjects(), task.executionId(), String.valueOf(task.attempt()));
        if (resolution.target() == null) {
            return resolution;
        }
        return ManagedTargetResolution.reserved(
                new GenerationFencedTarget(resolution.target(), () -> ownsActiveGeneration(ownership, task.functionName())));
    }

    private boolean ownsActiveGeneration(DispatchOwnership ownership, String functionName) {
        return ownership != null && !ownership.isReleased()
                && ownership.generation().equals(generations.activeGeneration(functionName));
    }

    /** Refuses a change to a function whose replica control a lease holds. */
    public void requireReplicaControlUnowned(String function) {
        locks.withLock(function, () -> {
            if (leases.ownerOf(function) != null) {
                throw new ReplicaOwnershipException(function);
            }
        });
    }

    @Override
    public Optional<ReplicaControlLease> acquireReplicaLease(FunctionGeneration expected, String owner, Duration ttl) {
        long deadline = leases.deadline(ttl);
        String name = expected.functionName();
        return locks.withLock(name, () -> {
            RegisteredFunction function = registry.getRegistered(name).orElse(null);
            if (!expected.equals(generations.activeGeneration(name)) || function == null
                    || function.managedDeploymentTarget().isEmpty() || leases.ownerOf(name) != null) {
                return Optional.<ReplicaControlLease>empty();
            }
            registry.applicationState().requireAvailable(name);
            return Optional.of(leases.grant(expected, owner, deadline));
        });
    }

    @Override
    public Optional<ReplicaControlLease> renewReplicaLease(ReplicaControlLease lease, Duration ttl) {
        long deadline = leases.deadline(ttl);
        return locks.withLock(lease.generation().functionName(), () -> leases.writes(lease)
                ? Optional.of(leases.grant(lease.generation(), lease.owner(), deadline))
                : Optional.<ReplicaControlLease>empty());
    }

    @Override
    public boolean setReplicas(ReplicaControlLease lease, ManagedDeploymentTarget target, int replicas) {
        if (replicas < 0 || !lease.generation().functionName().equals(target.functionName())) {
            throw new IllegalArgumentException("invalid leased target");
        }
        return locks.withLock(target.functionName(),
                () -> leases.writes(lease) && setReplicasLocked(target, replicas, lease));
    }

    @Override
    public boolean drainAndReleaseReplicaLease(ReplicaControlLease lease, ManagedDeploymentTarget target) {
        requireSameFunction(lease, target);
        return locks.withLock(target.functionName(), () -> {
            if (!leases.isRecorded(lease)) {
                return false;
            }
            if (!lease.generation().equals(generations.activeGeneration(target.functionName()))) {
                leases.release(lease);
                return true;
            }
            if (!drainReplicaLease(lease, target)) {
                return false;
            }
            leases.release(lease);
            // The lease narrowed concurrency to its ready replicas; hand back the function's own.
            generations.setEffectiveConcurrency(target.functionName(),
                    generations.configuredConcurrency(target.functionName()));
            generations.setReplicaDispatchPaused(lease.generation(), false);
            return true;
        });
    }

    @Override
    public Optional<ReplicaControlLease> recoverReplicaLease(
            ReplicaControlLease lease, ManagedDeploymentTarget target, Duration ttl) {
        long deadline = leases.deadline(ttl);
        requireSameFunction(lease, target);
        return locks.withLock(target.functionName(), () ->
                drainReplicaLease(lease, target) && !leases.expired(deadline)
                        ? Optional.of(leases.grant(lease.generation(), lease.owner(), deadline))
                        : Optional.<ReplicaControlLease>empty());
    }

    private static void requireSameFunction(ReplicaControlLease lease, ManagedDeploymentTarget target) {
        if (!lease.generation().functionName().equals(target.functionName())) {
            throw new IllegalArgumentException("invalid leased target");
        }
    }

    private boolean drainReplicaLease(ReplicaControlLease lease, ManagedDeploymentTarget target) {
        if (!leases.isRecorded(lease)
                || !lease.generation().equals(generations.activeGeneration(target.functionName()))
                || !isCurrentTarget(target)) {
            return false;
        }
        // Expiry permits draining, never new work; keep the fence on failure and through recovery.
        if (!generations.setReplicaDispatchPaused(lease.generation(), true)
                || generations.inFlight(target.functionName()) != 0) {
            return false;
        }
        if (!setReplicasLocked(target, 0, lease)) {
            return false;
        }
        ReplicaStatus status = getFreshReplicaStatus(target);
        return status.desiredReplicas() == 0 && status.readyReplicas() == 0;
    }

    @Override
    public boolean setReadyConcurrency(ReplicaControlLease lease, int readyReplicas) {
        if (readyReplicas < 0) {
            throw new IllegalArgumentException("negative ready replicas");
        }
        String name = lease.generation().functionName();
        return locks.withLock(name, () -> {
            if (!leases.writes(lease) || readyReplicas > generations.configuredConcurrency(name)) {
                return false;
            }
            // Zero pauses queued dispatch without revoking work that already owns a slot.
            if (!generations.setReplicaDispatchPaused(lease.generation(), true)) {
                return false;
            }
            generations.setEffectiveConcurrency(name, readyReplicas);
            if (readyReplicas > 0) {
                generations.setReplicaDispatchPaused(lease.generation(), false);
            }
            return true;
        });
    }

    @Override
    public boolean ownsReplicaLease(ReplicaControlLease lease) {
        return locks.withLock(lease.generation().functionName(), () -> leases.writes(lease));
    }

    @Override
    public boolean supportsPhysicalReplicaControl(ManagedDeploymentTarget target) {
        return requireProvider(target).supportsPhysicalReplicaControl(target.functionName());
    }

    @Override
    public boolean supportsEpochReplicaControl(ManagedDeploymentTarget target) {
        return requireProvider(target).supportsEpochReplicaControl(target.functionName());
    }

    @Override
    public Optional<ReplicaQuiesceToken> pauseReplicaAdmission(ReplicaControlLease lease, ManagedDeploymentTarget target) {
        return locks.withLock(target.functionName(), () -> {
            if (!currentReplicaWriter(lease, target)) {
                return Optional.<ReplicaQuiesceToken>empty();
            }
            ManagedDeploymentProvider provider = requireProvider(target);
            if (!provider.supportsEpochReplicaControl(target.functionName())) {
                return Optional.<ReplicaQuiesceToken>empty();
            }
            registry.applicationState().requireAvailable(target.functionName());
            try {
                var admission = provider.pauseReplicaAdmission(target.functionName());
                // The provider call can consume the lease. Expiry still does not release ownership.
                if (!currentReplicaWriter(lease, target)) {
                    return Optional.<ReplicaQuiesceToken>empty();
                }
                return admission.map(token -> new ReplicaQuiesceToken(lease, target, token));
            } finally {
                snapshot.invalidate(target.functionName());
            }
        });
    }

    @Override
    public boolean resumeRetainedReplicas(ReplicaControlLease lease, ManagedDeploymentTarget target,
                                          ReplicaQuiesceToken token, String admissionEpoch) {
        return locks.withLock(target.functionName(), () -> {
            if (!currentReplicaWriter(lease, target) || token == null || !lease.equals(token.lease())
                    || !target.equals(token.target()) || !token.admissionEpoch().equals(admissionEpoch)) {
                return false;
            }
            ManagedDeploymentProvider provider = requireProvider(target);
            if (!provider.supportsEpochReplicaControl(target.functionName())) {
                return false;
            }
            registry.applicationState().requireAvailable(target.functionName());
            try {
                boolean resumed = provider.resumeRetainedReplicas(target.functionName(), token.admission(), admissionEpoch);
                if (!currentReplicaWriter(lease, target)) {
                    // A provider call may outlast ownership. Close again, retaining all physical leases.
                    provider.pauseReplicaAdmission(target.functionName());
                    return false;
                }
                return resumed;
            } finally {
                snapshot.invalidate(target.functionName());
            }
        });
    }

    private boolean currentReplicaWriter(ReplicaControlLease lease, ManagedDeploymentTarget target) {
        return lease != null && lease.generation().functionName().equals(target.functionName())
                && leases.writes(lease) && isCurrentTarget(target);
    }

    private boolean isCurrentTarget(ManagedDeploymentTarget target) {
        return registry.getRegistered(target.functionName())
                .flatMap(RegisteredFunction::managedDeploymentTarget)
                .filter(target::equals)
                .isPresent();
    }

    /**
     * Non-blocking read for the periodic consumers (autoscaler, concurrency governor, ...).
     *
     * <p>Returns what is known now — a FRESH or STALE reading, or UNAVAILABLE — and schedules the
     * refresh in the background. There is deliberately no variant that hands back a bare
     * {@link ReplicaStatus} here: a periodic consumer must decide what to do without a measurement,
     * and the sealed {@link ReplicaObservation} is what stops "no reading" from silently becoming
     * zero replicas.</p>
     */
    @Override
    public ReplicaObservation observeReplicaStatus(ManagedDeploymentTarget target) {
        return snapshot.observe(target, this::fetchReplicaStatus);
    }

    /** Forced fresh read for wake-up and lifecycle paths (still single-flight, with a deadline). */
    public ReplicaStatus getFreshReplicaStatus(ManagedDeploymentTarget target) {
        return snapshot.refresh(target, this::fetchReplicaStatus);
    }

    /**
     * Drops the cached replica status for a function after a target change, removal or
     * re-registration, so the next read re-fetches instead of serving stale data.
     */
    public void invalidate(ManagedDeploymentTarget target) {
        snapshot.invalidate(target.functionName());
    }

    private ReplicaStatus fetchReplicaStatus(ManagedDeploymentTarget target) {
        return requireProvider(target).getReplicaStatus(target.functionName());
    }

    /**
     * Persists the new replica target and applies it through the backend provider.
     *
     * @return {@code false} when the function is no longer registered (e.g. a concurrent removal
     *         won the race); {@code true} once the change has been applied.
     */
    public boolean setReplicas(ManagedDeploymentTarget target, int replicas) {
        if (replicas < 0) {
            throw new IllegalArgumentException("replicas must be >= 0");
        }
        return locks.withLock(target.functionName(), () -> setReplicasLocked(target, replicas));
    }

    /**
     * Raises the function to at least {@code minimum} replicas and never lowers it: the decision is
     * taken under the function's operation lock on the durable target, so a target another caller
     * (the autoscaler, an operator) raised after this caller's own reading is left as it is. Returns
     * false when {@code expectedGeneration} is no longer the active one.
     */
    public boolean scaleUpTo(FunctionGeneration expectedGeneration,
                             ManagedDeploymentTarget target,
                             int minimum) {
        if (minimum < 1) {
            throw new IllegalArgumentException("minimum must be >= 1");
        }
        if (!expectedGeneration.functionName().equals(target.functionName())) {
            throw new IllegalArgumentException("generation and target must name the same function");
        }
        return locks.withLock(target.functionName(), () -> {
            if (!expectedGeneration.equals(generations.activeGeneration(target.functionName()))) {
                return false;
            }
            Integer desired = registry.getRegistered(target.functionName())
                    .map(RegisteredFunction::desiredReplicas).orElse(null);
            // Already high enough: keep that target, still re-applying it if an application is pending.
            return setReplicasLocked(target, desired != null && desired >= minimum ? desired : minimum);
        });
    }

    /** Applies a replica mutation only to the exact still-active P07 generation. */
    @Override
    public boolean setReplicas(FunctionGeneration expectedGeneration,
                               ManagedDeploymentTarget target,
                               int replicas) {
        if (replicas < 0) {
            throw new IllegalArgumentException("replicas must be >= 0");
        }
        if (!expectedGeneration.functionName().equals(target.functionName())) {
            throw new IllegalArgumentException("generation and target must name the same function");
        }
        return locks.withLock(target.functionName(), () -> {
            if (!expectedGeneration.equals(generations.activeGeneration(target.functionName()))) {
                return false;
            }
            return setReplicasLocked(target, replicas);
        });
    }

    /** Captures a generation only while the registry entry is still the observed object. */
    @Override
    @SuppressWarnings("ReferenceEquality") // A replacement with equal values is still a stale observation.
    public FunctionGeneration generationOf(RegisteredFunction observed) {
        return locks.withLock(observed.name(), () -> {
            if (registry.getRegistered(observed.name()).orElse(null) != observed) {
                return null;
            }
            return generations.activeGeneration(observed.name());
        });
    }

    private boolean setReplicasLocked(ManagedDeploymentTarget target, int replicas) {
        return setReplicasLocked(target, replicas, null);
    }

    /** {@code caller} is the lease the change is made under, or {@code null} for an unleased writer. */
    private boolean setReplicasLocked(ManagedDeploymentTarget target, int replicas, ReplicaControlLease caller) {
        ReplicaControlLease owner = leases.ownerOf(target.functionName());
        if (owner != null && !owner.equals(caller)) {
            throw new ReplicaOwnershipException(target.functionName());
        }
        FunctionApplicationState applicationState = registry.applicationState();
        applicationState.requireAvailable(target.functionName());
        RegisteredFunction existing = registry.getRegistered(target.functionName()).orElse(null);
        if (existing == null) {
            return false;
        }
        if (existing.managedDeploymentTarget().filter(target::equals).isEmpty()) {
            // A stale target (removed and re-registered under a different backend between the
            // caller's lookup and this locked re-check) is a no-op, not an error.
            return false;
        }

        RegisteredFunction updated = existing.withDesiredReplicas(replicas);
        boolean applicationPending = applicationState.isScalePending(target, replicas);
        if (updated.equals(existing) && !applicationPending) {
            return true;
        }
        // Durable-first: desired state is the operator's target, not a claim about current provider
        // state. A provider failure is returned to the caller, while the persisted target remains
        // available for retry and restart reconciliation.
        if (!updated.equals(existing)) {
            registry.put(updated);
        }
        applicationState.markScale(target, replicas);
        try {
            requireProvider(target).setReplicas(target.functionName(), replicas);
            applicationState.completeScale(target, replicas);
        } finally {
            // The target changed and the provider attempt may have partially applied it. Forget the
            // volatile observation on both success and failure so it is never presented as current.
            snapshot.invalidate(target.functionName());
        }
        return true;
    }

    /**
     * Deprovisions the target after the backend confirmed that {@code deploymentObjects}, the
     * objects persisted with the registration, name what its configuration would delete.
     */
    public void deprovision(ManagedDeploymentTarget target, Map<String, String> deploymentObjects) {
        ManagedDeploymentProvider provider = requireProvider(target);
        provider.verifyDeploymentObjects(target.functionName(), deploymentObjects);
        try {
            provider.deprovision(target.functionName());
        } finally {
            // Even a deprovision that only partly succeeded changed what the backend holds: a
            // status cached from before it would be read as truth by the next observer.
            snapshot.invalidate(target.functionName());
        }
    }

    public ManagedDeploymentProvider requireProvider(ManagedDeploymentTarget target) {
        return deploymentProviderResolver.requireBackend(target.backendId());
    }

    /** A reserved replica whose dispatch is refused once the task's generation is no longer active. */
    private record GenerationFencedTarget(ManagedInvocationTarget reserved, BooleanSupplier generationActive)
            implements ManagedInvocationTarget {
        @Override
        public CompletionStage<Void> ready() {
            return reserved.ready();
        }

        @Override
        public String endpointUrl() {
            return reserved.endpointUrl();
        }

        @Override
        public String replicaId() {
            return reserved.replicaId();
        }

        @Override
        public boolean markDispatched() {
            return generationActive.getAsBoolean() && reserved.markDispatched();
        }

        @Override
        public CompletionStage<Boolean> executionEvidence() {
            return reserved.executionEvidence();
        }

        @Override
        public void close() {
            reserved.close();
        }
    }
}
