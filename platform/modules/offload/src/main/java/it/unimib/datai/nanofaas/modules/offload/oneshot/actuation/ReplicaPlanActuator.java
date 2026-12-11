package it.unimib.datai.nanofaas.modules.offload.oneshot.actuation;

import it.unimib.datai.nanofaas.controlplaneapi.deployment.ManagedDeploymentTarget;
import it.unimib.datai.nanofaas.controlplaneapi.deployment.ReplicaObservation;
import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionCatalogView;
import it.unimib.datai.nanofaas.controlplaneapi.registry.ManagedReplicaControl;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import it.unimib.datai.nanofaas.controlplaneapi.registry.ReplicaControlLease;
import it.unimib.datai.nanofaas.common.model.*;
import it.unimib.datai.nanofaas.executionruntimeapi.FunctionGeneration;
import it.unimib.datai.nanofaas.modules.offload.oneshot.auction.*;
import it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.*;
import it.unimib.datai.nanofaas.p2papi.*;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.*;
import org.springframework.context.SmartLifecycle;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;

/** Sole replica writer. Uncertain preparation retains ownership and announced capacity until drain. */
public final class ReplicaPlanActuator implements SmartLifecycle,AutoCloseable {
    public static final String READY_TOPIC="nanofaas.oneshot.ready.v1";
    public static final String LOGICAL_READY_TOPIC="nanofaas.oneshot.ready.v2";
    private static final class Preparation {
        final EpochOutcome outcome; final AuctionSnapshot snapshot; final long deadline,started;
        final Map<String,Assignment> received=new ConcurrentHashMap<>(),acknowledged=new ConcurrentHashMap<>();
        final Map<String,Assignment> committedInbound=new ConcurrentHashMap<>();
        volatile Map<String,Assignment> localReady=Map.of(); volatile boolean closed,failed;
        long lifecycle; final Duration peerTimeout; int remainingSends;
        final Set<String> receivedClosures=ConcurrentHashMap.newKeySet();
        final Set<String> ackSent=ConcurrentHashMap.newKeySet();
        final Map<String,PlanActivation.ConfirmationReason> sendResults=new ConcurrentHashMap<>();
        Preparation(EpochOutcome outcome,long deadline,Duration peerTimeout) { this.peerTimeout=peerTimeout; remainingSends=Math.max(1,2*outcome.snapshot().peerIncarnations().size()); this.outcome=outcome; snapshot=outcome.snapshot();this.deadline=deadline; started=outcome.timing()==null?System.nanoTime():outcome.timing().nanos().getAsLong(); }
    }
    private final ManagedReplicaControl control; private final FunctionCatalogView catalog; private final PeerTransport peers;
    private final Supplier<Instant> now; private final BooleanSupplier clockHealthy;
    private final Duration preparationBudget,drainGrace;
    private final String owner="one-shot:"+UUID.randomUUID();
    private final Map<String,ManagedDeploymentTarget> leaseTargets=new ConcurrentHashMap<>();
    private final boolean enabled;
    private final Map<String,ReplicaControlLease> leases=new ConcurrentHashMap<>();
    private final AtomicReference<Instant> reservedUntil=new AtomicReference<>(Instant.MIN);
    private final AtomicReference<Preparation> preparing=new AtomicReference<>(),receiving=new AtomicReference<>();
    private final AtomicReference<ActiveRoutingPlan> active=new AtomicReference<>(),pending=new AtomicReference<>();
    private record LogicalReady(ActiveRoutingPlan plan,EpochTiming timing) {}
    private final AtomicReference<LogicalReady> logicalReady=new AtomicReference<>();
    private final AtomicReference<LogicalEpoch> logicalEpoch=new AtomicReference<>();
    private final class LogicalEpoch {
        final EpochOutcome outcome;
        final Mono<PlanActivation> activation;
        LogicalEpoch(EpochOutcome outcome,Duration budget,Duration peerTimeout) {
            this.outcome=outcome;
            long token=lifecycle;
            activation=Mono.defer(()-> {
                var timing=outcome.timing();
                if(!running || token!=lifecycle || logicalEpoch.get()!=this || timing.expired(timing.expiryDeadline()))
                    return Mono.just(failed("logical activation retired or expired"));
                long deadline=timing.nanos().getAsLong()+Math.min(budget.toNanos(),timing.remaining(timing.expiryDeadline()).toNanos());
                var p=new Preparation(outcome,deadline,peerTimeout);p.lifecycle=token;
                if(!preparing.compareAndSet(null,p)) return Mono.just(failed("preparation already active"));
                // Retirement closes old routing before any physical allocation changes.
                logicalReady.set(null);receiving.set(p);
                return Mono.using(()->p,preparation->Mono.fromCallable(()->apply(preparation)).subscribeOn(scheduler),
                        preparation->preparing.compareAndSet(preparation,null),true);
            }).cache();
        }
    }
    private final AuctionCodec codec=new AuctionCodec(); private final Scheduler scheduler=Schedulers.newBoundedElastic(1,1,"one-shot-actuation");
    private volatile PeerSubscription subscription,logicalSubscription; private volatile boolean running; private volatile long lifecycle;
    public ReplicaPlanActuator(ManagedReplicaControl control,FunctionCatalogView catalog,PeerTransport peers,Supplier<Instant> now,BooleanSupplier clockHealthy,Duration preparationBudget,Duration drainGrace) {
        this(control,catalog,peers,now,clockHealthy,preparationBudget,drainGrace,true);
    }
    public ReplicaPlanActuator(ManagedReplicaControl control,FunctionCatalogView catalog,PeerTransport peers,Supplier<Instant> now,BooleanSupplier clockHealthy,Duration preparationBudget,Duration drainGrace,boolean enabled) {
        this.enabled=enabled;
        this.control=control;this.catalog=catalog;this.peers=peers;this.now=now;this.clockHealthy=clockHealthy;this.preparationBudget=preparationBudget;this.drainGrace=drainGrace;
        if(preparationBudget.isZero() || preparationBudget.isNegative() || drainGrace.isNegative()) throw new IllegalArgumentException("invalid actuation duration");
    }
    @Override public boolean isAutoStartup() { return enabled; }
    @Override public synchronized void start() {
        if(running || !enabled) return; long token=++lifecycle;
        logicalSubscription=peers.subscribe(LOGICAL_READY_TOPIC,(sender,bytes)->Mono.fromCallable(()->running && lifecycle==token?receiveLogical(sender,bytes):new byte[]{0}));
        subscription=peers.subscribe(READY_TOPIC,(sender,bytes)->Mono.fromCallable(()->running && lifecycle==token?receive(sender,bytes):new byte[]{0}));running=true;
    }
    @Override public synchronized void stop() { running=false;lifecycle++;if(subscription!=null) subscription.close();if(logicalSubscription!=null) logicalSubscription.close();pending.set(null);logicalEpoch.set(null);logicalReady.set(null); }
    @Override public boolean isRunning() { return running; }
    @Override public int getPhase() { return Integer.MAX_VALUE-2045; }
    @Override public void close() { stop();scheduler.dispose(); }
    /** Local ingress may queue while dispatch is paused for a physical allocation change. */
    public Optional<AllocationTransition> transitionQueueNode(String functionName) {
        var p=preparing.get();
        if(!running || p==null || p.lifecycle!=lifecycle || p.closed || p.outcome.timing()==null
                || logicalReady.get()!=null || !p.snapshot.identities().containsKey(functionName)) return Optional.empty();
        return Optional.of(new AllocationTransition(p.snapshot.nodeId(),p.snapshot.epoch()));
    }
    public Optional<ActiveRoutingPlan> activePlan() {
        var logical=logicalReady.get();
        if(logical!=null) return routable(logical) && validOwnership(logical.plan())?Optional.of(logical.plan()):Optional.empty();
        if(logicalEpoch.get()!=null) return Optional.empty();
        var next=pending.get();var time=now.get();
        if(next!=null && next.validAt(time) && validOwnership(next)) {
            if(pending.compareAndSet(next,null)) active.set(next);
        }
        var plan=active.get(); return plan!=null && plan.validAt(time) && validOwnership(plan)?Optional.of(plan):Optional.empty();
    }
    /**
     * A logical plan routes through its epoch and then until the next activation retires it, for at
     * most half a period more. A node whose next preparation was triggered late would otherwise have
     * no plan between its epochs and send every original to the cloud; no allocation changes before
     * that activation, so the previous plan still describes the replicas in place.
     */
    private static boolean routable(LogicalReady logical) {
        var timing=logical.timing();
        long grace=(timing.expiryDeadline()-timing.activationDeadline())/2;
        return !timing.expired(timing.expiryDeadline()+grace);
    }
    private boolean validOwnership(ActiveRoutingPlan plan) {
        if(!running || logicalEpoch.get()==null && !clockHealthy.getAsBoolean() || peers.localEndpoint().filter(e->e.peerId().equals(plan.nodeId()) && e.incarnation().equals(plan.incarnation())).isEmpty()) return false;
        return plan.functions().entrySet().stream().allMatch(e->{ var lease=leases.get(e.getKey());return lease!=null && lease.generation().id()==e.getValue().generation() && control.ownsReplicaLease(lease) && generation(e.getKey(),e.getValue().generation()); });
    }
    private RegisteredFunction function(String name) { return catalog.listRegistered().stream().filter(f->f.name().equals(name)).findFirst().orElseThrow(()->new IllegalStateException("function removed: "+name)); }
    private boolean generation(String name,long id) {
        try { var gen=control.generationOf(function(name));return gen!=null && gen.id()==id; } catch(IllegalStateException removed) { return false; }
    }
    private void check(Preparation p) {
        if(nanos(p)-p.deadline>=0) throw new IllegalStateException("preparation expired or clock unavailable");
        checkOwnershipAndWindow(p);
    }
    private void checkOwnershipAndWindow(Preparation p) {
        if(!running || p.lifecycle!=lifecycle || Thread.currentThread().isInterrupted() || !windowOpen(p)) throw new IllegalStateException("preparation expired or clock unavailable");
        var local=peers.localEndpoint().orElseThrow();if(!local.peerId().equals(p.snapshot.nodeId()) || !local.incarnation().equals(p.snapshot.incarnation())) throw new IllegalStateException("local incarnation changed");
        p.snapshot.identities().forEach((name,id)-> { if(!generation(name,id.generation())) throw new IllegalStateException("function generation changed"); });
    }
    public Mono<PlanActivation> prepare(EpochOutcome outcome) { return prepare(outcome,preparationBudget); }
    public Mono<PlanActivation> prepare(EpochOutcome outcome,Duration budget) { return prepare(outcome,budget,null); }
    public Mono<PlanActivation> prepare(EpochOutcome outcome,Duration budget,Duration peerTimeout) {
        if(peerTimeout!=null && (peerTimeout.isZero() || peerTimeout.isNegative() || peerTimeout.compareTo(Duration.ofHours(1))>0)) throw new IllegalArgumentException("invalid peer timeout");
        if(budget==null || budget.isZero() || budget.isNegative() || budget.compareTo(Duration.ofHours(1))>0) throw new IllegalArgumentException("invalid preparation budget");
        return Mono.defer(()-> {
            if(outcome.status()!=EpochOutcome.Status.FIXED_ROUNDS_COMPLETED || outcome.snapshot()==null || outcome.input()==null) return Mono.just(failed("only a completed fixed-round auction with frozen input can prepare"));
            if(outcome.timing()!=null) return Mono.just(stageLogical(outcome,budget,peerTimeout));
            if(logicalEpoch.get()!=null) return Mono.just(failed("cannot mix logical and legacy preparation"));
            activePlan();
            var current=active.get();
            if((current!=null && outcome.snapshot().validFrom().isBefore(current.endsAt())) || outcome.snapshot().validFrom().isBefore(reservedUntil.get())) return Mono.just(failed("epoch windows overlap reserved commitments"));
            var waiting=pending.get();if(waiting!=null && now.get().isBefore(waiting.endsAt())) return Mono.just(failed("a prepared plan already exists"));
            long until=Duration.between(now.get(),outcome.snapshot().validFrom()).toNanos();
            var p=new Preparation(outcome,System.nanoTime()+Math.min(budget.toNanos(),Math.max(0,until)),peerTimeout);
            p.lifecycle=lifecycle;
            if(!preparing.compareAndSet(null,p)) return Mono.just(failed("preparation already active"));
            receiving.set(p);
            return Mono.using(()->p,
                    preparation->Mono.fromCallable(()->apply(preparation)).subscribeOn(scheduler),
                    preparation->preparing.compareAndSet(preparation,null),true);
        });
    }
    private synchronized PlanActivation stageLogical(EpochOutcome outcome,Duration budget,Duration peerTimeout) {
        if(!running || preparing.get()!=null || active.get()!=null || pending.get()!=null)
            return failed("logical staging unavailable or legacy plan retained");
        var prior=logicalEpoch.get();
        if(prior!=null && (!prior.outcome.timing().sessionId().equals(outcome.timing().sessionId()) || outcome.epoch()<=prior.outcome.epoch()))
            return failed("logical session changed or epoch is not monotonic");
        var timing=outcome.timing();
        if(!timing.startsAt().equals(outcome.snapshot().validFrom()) || !timing.endsAt().equals(outcome.snapshot().validUntil())
                || timing.expired(timing.activationDeadline())) return failed("logical negotiation expired or labels differ");
        logicalEpoch.set(new LogicalEpoch(outcome,budget,peerTimeout));
        return new PlanActivation(PlanActivation.Status.NEGOTIATED,null,outcome.snapshot().desiredReplicas(),Map.of(),"negotiated; explicit activation required",now.get());
    }
    public Mono<PlanActivation> activate(String sessionId,long epoch) {
        return Mono.defer(()-> {
            var staged=logicalEpoch.get();
            if(staged==null || staged.outcome.epoch()!=epoch || !staged.outcome.timing().sessionId().equals(sessionId))
                return Mono.just(failed("logical epoch is not staged"));
            return staged.activation;
        });
    }
    private long nanos(Preparation p) { return p.outcome.timing()==null?System.nanoTime():p.outcome.timing().nanos().getAsLong(); }
    private boolean windowOpen(Preparation p) {
        return p.outcome.timing()==null?clockHealthy.getAsBoolean() && now.get().isBefore(p.snapshot.validFrom())
                :!p.outcome.timing().expired(p.outcome.timing().expiryDeadline());
    }
    private PlanActivation failed(String reason) { return new PlanActivation(PlanActivation.Status.FAILED,null,Map.of(),Map.of(),reason,now.get()); }
    private void validate(Preparation p) {
        var selected=p.snapshot.identities().keySet();
        if(!selected.containsAll(leases.keySet())) throw new IllegalArgumentException("drain removed functions before changing scope");
        for(var row:p.snapshot.baseProblem().functions()) {
            var f=function(row.id());var spec=f.spec();var cc=spec.scalingConfig()==null?null:spec.scalingConfig().concurrencyControl();
            if((spec.concurrency()==null || spec.concurrency()<p.snapshot.desiredReplicas().getOrDefault(row.id(),0)) || spec.env()==null || !"true".equals(spec.env().get("NANOFAAS_ONE_SHOT_PROFILE")) || !"1".equals(spec.env().get("NANOFAAS_MAX_CONCURRENT_HANDLERS"))
                || cc==null || cc.mode()!=ConcurrencyControlMode.STATIC_PER_POD || !Integer.valueOf(1).equals(cc.targetInFlightPerPod()) || spec.scalingConfig().strategy()==ScalingStrategy.HPA
                || spec.resources()==null || spec.resources().limits()==null || !Long.valueOf(row.memoryMiB()).equals(spec.resources().limits().memoryMiB()==null?null:spec.resources().limits().memoryMiB().longValue())
                || !control.supportsPhysicalReplicaControl(f.managedDeploymentTarget().orElseThrow())
                || p.outcome.timing()!=null && !control.supportsEpochReplicaControl(f.managedDeploymentTarget().orElseThrow())) throw new IllegalArgumentException("function not eligible for physical one-shot: "+row.id());
        }
    }
    private ReplicaObservation.Available observation(Preparation p,ManagedDeploymentTarget target) throws InterruptedException {
        while(true) {
            check(p);var observed=control.observeReplicaStatus(target);
            if(observed instanceof ReplicaObservation.Available available && available.state()==ReplicaObservation.State.FRESH) return available;
            Thread.sleep(20);
        }
    }
    private PlanActivation apply(Preparation p) {
        var desired = new LinkedHashMap<String, Integer>();
        var ready = new LinkedHashMap<String, Integer>();
        try {
            check(p);
            validate(p);
            var targets = acquireTargets(p);
            pauseDispatch(p, targets);
            allocateReplicas(p, targets, desired);
            observeReadiness(p, targets, desired, ready);
            var localRates = installLocalReadiness(p, ready);
            publishLocalReadiness(p, ready, localRates);

            boolean degraded = !desired.equals(p.snapshot.desiredReplicas());
            degraded |= confirmAssignments(p);
            // Confirmation expiry cannot revoke an already published safe local plan.
            // Ownership, generation, cancellation and epoch expiry remain mandatory.
            if (p.outcome.timing() == null) {
                check(p);
            } else {
                checkOwnershipAndWindow(p);
            }
            degraded |= incompleteReadiness(p, ready);
            var plan = routingPlan(p, ready, localRates, p.acknowledged.values());
            if (p.outcome.timing() == null) {
                pending.set(plan);
            } else {
                publishLogical(p, plan);
            }
            p.closed = true;
            return new PlanActivation(degraded ? PlanActivation.Status.DEGRADED : PlanActivation.Status.PREPARED,
                    plan, desired, ready, "ready subset; unacknowledged outbound goes to terminal cloud", now.get(), diagnostics(p, plan));
        } catch (InterruptedException | RuntimeException failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            p.failed = true;
            p.closed = true;
            return new PlanActivation(PlanActivation.Status.FAILED, null, desired, ready, failure.getMessage(), now.get());
        }
    }
    private Map<String, ManagedDeploymentTarget> acquireTargets(Preparation p) {
        var targets = new HashMap<String, ManagedDeploymentTarget>();
        Duration ttl = (p.outcome.timing() == null ? Duration.between(now.get(), p.snapshot.validUntil())
                : p.outcome.timing().remaining(p.outcome.timing().expiryDeadline())).plus(drainGrace);
        for (var row : p.snapshot.baseProblem().functions()) {
            var id = p.snapshot.identities().get(row.id());
            var existing = leases.get(row.id());
            if (existing != null && existing.generation().id() != id.generation()) {
                leases.remove(row.id(), existing);
                existing = null;
            }
            var generation = new FunctionGeneration(row.id(), id.generation());
            var acquired = existing == null
                    ? control.acquireReplicaLease(generation, owner, ttl)
                    : control.renewReplicaLease(existing, ttl);
            // Recover without releasing ownership or reopening dispatch before the new plan is ready.
            if (acquired.isEmpty() && existing != null) {
                var target = leaseTargets.get(row.id());
                if (target != null) acquired = control.recoverReplicaLease(existing, target, ttl);
            }
            leases.put(row.id(), acquired.orElseThrow(() -> new IllegalStateException("replica ownership unavailable: " + row.id())));
            targets.put(row.id(), function(row.id()).managedDeploymentTarget().orElseThrow());
            leaseTargets.put(row.id(), targets.get(row.id()));
        }
        return targets;
    }
    private void pauseDispatch(Preparation p, Map<String, ManagedDeploymentTarget> targets) {
        if (p.outcome.timing() == null) return;
        for (var row : p.snapshot.baseProblem().functions()) {
            if (!control.setReadyConcurrency(leases.get(row.id()), 0)) throw new IllegalStateException("queued dispatch pause rejected");
            control.pauseReplicaAdmission(leases.get(row.id()), targets.get(row.id()))
                    .orElseThrow(() -> new IllegalStateException("physical admission pause rejected"));
        }
    }
    private void allocateReplicas(Preparation p, Map<String, ManagedDeploymentTarget> targets,
                                  Map<String, Integer> desired) throws InterruptedException {
        var rows = p.snapshot.baseProblem().functions();
        var current = new LinkedHashMap<String, Integer>();
        long used = 0;
        for (var row : rows) {
            int count = observation(p, targets.get(row.id())).status().desiredReplicas();
            current.put(row.id(), count);
            used = Math.addExact(used, Math.multiplyExact(row.memoryMiB(), count));
        }
        long budget = p.snapshot.baseProblem().memoryCapacityMiB();
        if (used > budget) throw new IllegalStateException("existing physical memory exceeds budget");
        var old = active.get();
        boolean protectedOld = p.outcome.timing() == null
                && ((old != null && now.get().isBefore(old.endsAt())) || now.get().isBefore(reservedUntil.get()));
        // Drain reductions before allocating increases. A live epoch retains its immutable capacity.
        for (var row : rows) {
            int requested = p.snapshot.desiredReplicas().get(row.id());
            int count = current.get(row.id());
            int minimum = 0;
            if (protectedOld && old != null && now.get().isBefore(old.endsAt())) {
                var prior = old.functions().get(row.id());
                if (prior != null) {
                    double rate = prior.localRate() + prior.inbound().stream().mapToLong(Assignment::quantity).sum() * old.flowQuantum();
                    minimum = rate == 0 ? 0 : (int) Math.max(1, Math.ceil(rate * prior.demandSeconds() / prior.utilization() - 1e-9));
                }
            }
            if (p.outcome.timing() == null && now.get().isBefore(reservedUntil.get())) minimum = Math.max(minimum, count);
            int target = Math.max(minimum, requested);
            if (target < count) {
                if (!control.setReplicas(leases.get(row.id()), targets.get(row.id()), target)) throw new IllegalStateException("leased downscale rejected");
                int actual = observation(p, targets.get(row.id())).status().desiredReplicas();
                used -= Math.multiplyExact(count - actual, row.memoryMiB());
                current.put(row.id(), actual);
            }
            desired.put(row.id(), target);
        }
        if (used > budget) throw new IllegalStateException("physical overlap memory exceeds budget");
        for (var row : rows) {
            int count = current.get(row.id());
            int target = desired.get(row.id());
            int growth = (int) Math.min(Math.max(0, target - count), (budget - used) / row.memoryMiB());
            target = count + growth;
            if (target != count && !control.setReplicas(leases.get(row.id()), targets.get(row.id()), target)) throw new IllegalStateException("leased upscale rejected");
            used += growth * row.memoryMiB();
            desired.put(row.id(), target);
        }
    }
    private void observeReadiness(Preparation p, Map<String, ManagedDeploymentTarget> targets,
                                  Map<String, Integer> desired, Map<String, Integer> ready) throws InterruptedException {
        var rows = p.snapshot.baseProblem().functions();
        if (p.outcome.timing() != null) {
            check(p);
            for (var row : rows) {
                // Physical readiness excludes quiesced slots. Reopen the current pool while
                // queued dispatch remains paused, then measure its actual ready capacity.
                var lease = leases.get(row.id());
                var target = targets.get(row.id());
                var token = control.pauseReplicaAdmission(lease, target)
                        .orElseThrow(() -> new IllegalStateException("current pool capability unavailable"));
                if (!control.resumeRetainedReplicas(lease, target, token, token.admissionEpoch())) throw new IllegalStateException("current pool resume rejected");
            }
        }
        for (var row : rows) {
            int count = Math.min(desired.get(row.id()), observation(p, targets.get(row.id())).status().readyReplicas());
            if (p.outcome.timing() == null && !control.setReadyConcurrency(leases.get(row.id()), count)) throw new IllegalStateException("ready admission fence rejected: " + row.id());
            ready.put(row.id(), count);
        }
    }
    private Map<String, Double> installLocalReadiness(Preparation p, Map<String, Integer> ready) {
        var localReady = new LinkedHashMap<String, Assignment>();
        var localRates = new HashMap<String, Double>();
        double quantum = p.outcome.input().flowQuantum();
        for (var row : p.snapshot.baseProblem().functions()) {
            long capacity = (long) Math.min(9007199254740991d, Math.floor(ready.get(row.id()) * row.utilization() / row.demandSeconds()));
            var inbound = p.snapshot.assignments().values().stream()
                    .filter(a -> a.sellerId().equals(p.snapshot.nodeId()) && a.function().equals(row.id()))
                    .sorted(Comparator.comparing(Assignment::id)).toList();
            for (var grant : inbound) {
                long quantity = Math.min(grant.quantity(), capacity);
                if (grant.readyConfirmed() && quantity < grant.quantity()) throw new IllegalStateException("confirmed inbound cannot be revoked");
                localReady.put(grant.id(), grant.confirm(quantity));
                capacity -= quantity;
            }
            localRates.put(row.id(), Math.min(row.fixedLocal(), capacity) * quantum);
        }
        // Keep the function/assignment order used by READY batches after extracting this phase.
        p.localReady = Collections.unmodifiableMap(localReady);
        if (p.outcome.timing() == null && localReady.values().stream().anyMatch(a -> a.quantity() > 0)) {
            reservedUntil.accumulateAndGet(p.snapshot.validUntil(), (a, b) -> a.isAfter(b) ? a : b);
        }
        return localRates;
    }
    private void publishLocalReadiness(Preparation p, Map<String, Integer> ready, Map<String, Double> localRates) {
        if (p.outcome.timing() == null) return;
        check(p);
        // Install seller/local readiness before advertising or acknowledging any grant.
        publishLogical(p, routingPlan(p, ready, localRates, List.of()));
        for (var row : p.snapshot.baseProblem().functions()) {
            if (!control.setReadyConcurrency(leases.get(row.id()), ready.get(row.id()))) throw new IllegalStateException("queued dispatch resume rejected");
        }
    }
    private boolean confirmAssignments(Preparation p) throws InterruptedException {
        boolean degraded = false;
        for (var peer : p.snapshot.peerIncarnations().keySet()) {
            var confirmations = p.localReady.values().stream().filter(a -> a.buyerId().equals(peer)).toList();
            if (!send(p, peer, AuctionCodec.Phase.READY, confirmations)) degraded = true;
        }
        // A buyer routes only after the seller acknowledges its matching READY_ACK.
        for (var peer : p.snapshot.peerIncarnations().keySet()) {
            while (windowOpen(p) && p.deadline - nanos(p) > Math.min(Duration.ofMillis(100).toNanos(), preparationBudget.toNanos() / 10)
                    && !receivedForSeller(p, peer)) Thread.sleep(20);
            if (!receivedForSeller(p, peer)) degraded = true;
            var confirmations = p.received.values().stream().filter(a -> a.sellerId().equals(peer)).toList();
            if (!confirmations.isEmpty() && send(p, peer, AuctionCodec.Phase.READY_ACK, confirmations)) {
                confirmations.forEach(a -> p.acknowledged.put(a.id(), a));
            }
        }
        return degraded;
    }
    private boolean incompleteReadiness(Preparation p, Map<String, Integer> ready) {
        for (var row : p.snapshot.baseProblem().functions()) {
            long confirmed = p.acknowledged.values().stream().filter(a -> a.function().equals(row.id()))
                    .mapToLong(Assignment::quantity).sum();
            long negotiated = p.snapshot.assignments().values().stream()
                    .filter(a -> a.buyerId().equals(p.snapshot.nodeId()) && a.function().equals(row.id()))
                    .mapToLong(Assignment::quantity).sum();
            if (ready.get(row.id()) < p.snapshot.desiredReplicas().get(row.id()) || confirmed < negotiated) return true;
        }
        return false;
    }
    private List<PlanActivation.AssignmentDiagnostic> diagnostics(Preparation p,ActiveRoutingPlan plan) {
        return p.snapshot.assignments().values().stream().sorted(Comparator.comparing(Assignment::id)).map(a -> {
            boolean buyer=a.buyerId().equals(p.snapshot.nodeId());
            var confirmed=buyer?p.acknowledged.get(a.id()):p.committedInbound.get(a.id());
            var reason=confirmed!=null?(confirmed.quantity()==a.quantity()?PlanActivation.ConfirmationReason.CONFIRMED:PlanActivation.ConfirmationReason.PARTIAL_READY)
                    :buyer?(p.received.containsKey(a.id())?p.sendResults.getOrDefault(a.sellerId()+":"+AuctionCodec.Phase.READY_ACK,PlanActivation.ConfirmationReason.NOT_ATTEMPTED_TIME_WINDOW):PlanActivation.ConfirmationReason.READY_NOT_RECEIVED)
                    :PlanActivation.ConfirmationReason.ACK_NOT_RECEIVED;
            return new PlanActivation.AssignmentDiagnostic(now.get(),Math.max(0,nanos(p)-p.started)/1e9,
                    p.outcome.timing()==null?null:p.outcome.timing().sessionId(),p.snapshot.nodeId(),p.snapshot.epoch(),p.snapshot.round(),
                    a.id(),a.function(),a.version(),a.buyerGeneration(),a.sellerGeneration(),a.buyerId(),a.buyerIncarnation(),
                    a.sellerId(),a.sellerIncarnation(),a.quantity(),confirmed==null?0:confirmed.quantity(),
                    p.received.containsKey(a.id()),p.ackSent.contains(a.id()),p.committedInbound.containsKey(a.id()),
                    p.acknowledged.containsKey(a.id()),reason,plan.functions().get(a.function()).cloudRate());
        }).toList();
    }
    private synchronized void publishLogical(Preparation p,ActiveRoutingPlan plan) {
        var staged=logicalEpoch.get();
        if(!running || p.lifecycle!=lifecycle || staged==null || staged.outcome!=p.outcome)
            throw new IllegalStateException("logical activation retired");
        logicalReady.set(new LogicalReady(plan,p.outcome.timing()));
    }
    private ActiveRoutingPlan routingPlan(Preparation p,Map<String,Integer> ready,Map<String,Double> localRates,Collection<Assignment> acknowledged) {
        var plans=new LinkedHashMap<String,ActiveRoutingPlan.FunctionPlan>();double quantum=p.outcome.input().flowQuantum();
        for(var row:p.snapshot.baseProblem().functions()) {
            var id=p.snapshot.identities().get(row.id());
            var inbound=p.localReady.values().stream().filter(a->a.function().equals(row.id())).toList();
            var outbound=acknowledged.stream().filter(a->a.function().equals(row.id())).toList();
            var prediction=p.outcome.input().forecasts().get(row.id()).rate();double forecast=prediction==null?0:prediction;double local=localRates.get(row.id());
            double cloud=Math.max(0,forecast-local-outbound.stream().mapToLong(Assignment::quantity).sum()*quantum);
            plans.put(row.id(),new ActiveRoutingPlan.FunctionPlan(id.version(),id.generation(),ready.get(row.id()),local,cloud,forecast,row.memoryMiB(),row.demandSeconds()/quantum,row.utilization(),inbound,outbound));
        }
        return new ActiveRoutingPlan(p.snapshot.nodeId(),p.snapshot.incarnation(),p.snapshot.epoch(),p.snapshot.revision(),p.snapshot.validFrom(),p.snapshot.validUntil(),quantum,plans,p.outcome.input().localFallback());
    }
    private boolean receivedForSeller(Preparation p,String peer) { return p.receivedClosures.contains(peer); }
    private byte[] receive(String sender,byte[] bytes) {
        var p=receiving.get();if(p==null || p.outcome.timing()!=null) return new byte[]{0};
        AuctionCodec.Batch batch;try { batch=codec.decode(bytes); } catch(IllegalArgumentException invalid) { return new byte[]{0}; }
        return receiveBatch(p,sender,batch);
    }
    private byte[] receiveLogical(String sender,byte[] bytes) {
        var p=receiving.get();if(p==null || p.outcome.timing()==null) return new byte[]{0};
        AuctionCodec.LogicalBatch logical;
        try { logical=codec.decodeLogical(bytes); } catch(IllegalArgumentException invalid) { return new byte[]{0}; }
        if(!logical.sessionId().equals(p.outcome.timing().sessionId()) || logical.maxRounds()!=p.outcome.rounds()) return new byte[]{0};
        return receiveBatch(p,sender,logical.batch());
    }
    private byte[] receiveBatch(Preparation p,String sender,AuctionCodec.Batch batch) {
        if(!Objects.equals(p.snapshot.peerIncarnations().get(sender),batch.incarnation()) || !sender.equals(batch.senderId()) || batch.epoch()!=p.snapshot.epoch() || batch.round()!=p.snapshot.round()
            || Double.compare(batch.flowQuantum(),p.outcome.input().flowQuantum())!=0 || !batch.startsAt().equals(p.snapshot.validFrom()) || !batch.endsAt().equals(p.snapshot.validUntil()) || !windowOpen(p) || p.failed || p.lifecycle!=lifecycle) return new byte[]{0};
        synchronized(p) {
            // Staged from this batch: a second READY for the same grant must match the first, as across batches (#325).
            var staged=new HashMap<String,Assignment>();
            for(var message:batch.messages()) {
                var a=message.assignment();if(a==null || !a.readyConfirmed() || !message.target().equals(p.snapshot.nodeId())) return new byte[]{0};
                var sameBatch=staged.putIfAbsent(a.id(),a);if(sameBatch!=null && !sameBatch.equals(a)) return new byte[]{0};
                var original=p.snapshot.assignments().get(a.id());
                if(original==null || a.quantity()>original.quantity() || !original.confirm(a.quantity()).equals(a) || !generation(a.function(),p.snapshot.identities().get(a.function()).generation())) return new byte[]{0};
                if(batch.phase()==AuctionCodec.Phase.READY) { if(p.closed && !a.equals(p.received.get(a.id()))) return new byte[]{0}; if(!a.sellerId().equals(sender) || !a.buyerId().equals(p.snapshot.nodeId())) return new byte[]{0};var prior=p.received.get(a.id());if(prior!=null && !prior.equals(a)) return new byte[]{0}; }
                else if(batch.phase()==AuctionCodec.Phase.READY_ACK) { if(!a.buyerId().equals(sender) || !a.sellerId().equals(p.snapshot.nodeId()) || !a.equals(p.localReady.get(a.id()))) return new byte[]{0}; }
                else return new byte[]{0};
            }
            if(batch.phase()==AuctionCodec.Phase.READY) { batch.messages().forEach(m->p.received.put(m.assignment().id(),m.assignment()));p.receivedClosures.add(sender); }
            else if(batch.phase()==AuctionCodec.Phase.READY_ACK) batch.messages().forEach(m->p.committedInbound.put(m.assignment().id(),m.assignment()));
            else return new byte[]{0};
        }
        return new byte[]{1};
    }
    private boolean send(Preparation p,String peer,AuctionCodec.Phase phase,List<Assignment> assignments) throws InterruptedException {
        String key=peer+":"+phase;
        p.sendResults.put(key,PlanActivation.ConfirmationReason.NOT_ATTEMPTED_TIME_WINDOW);
        var messages=assignments.stream().map(a->new AuctionMessage(new AuctionMessage.Envelope(1,p.snapshot.nodeId(),p.snapshot.incarnation(),p.snapshot.epoch(),p.snapshot.round(),phase+":"+a.id(),p.snapshot.revision(),p.snapshot.validFrom(),p.snapshot.validUntil()),AuctionMessage.Kind.READY_CONFIRM,peer,null,null,a)).toList();
        var batch=new AuctionCodec.Batch(1,p.snapshot.nodeId(),p.snapshot.incarnation(),p.snapshot.epoch(),p.snapshot.round(),phase,p.snapshot.validFrom(),p.snapshot.validUntil(),false,messages,p.outcome.input().flowQuantum());
        byte[] bytes=p.outcome.timing()==null?codec.encode(batch):codec.encodeLogical(p.outcome.timing().sessionId(),p.outcome.rounds(),batch);
        long started=nanos(p);
        long remaining=Math.max(0,p.deadline-started);
        long allowance=p.peerTimeout==null?Math.min(Math.max(0,remaining-Math.min(Duration.ofMillis(100).toNanos(),preparationBudget.toNanos()/10)),Duration.ofMillis(500).toNanos())
                :Math.min(p.peerTimeout.toNanos(),remaining/Math.max(1,p.remainingSends));
        p.remainingSends=Math.max(0,p.remainingSends-1);
        long sendDeadline=started+allowance;
        while(nanos(p)-sendDeadline<0 && windowOpen(p)) {
            if(p.outcome.timing()==null) check(p); else checkOwnershipAndWindow(p);
            var timeout=Duration.ofNanos(Math.max(1,Math.min(p.peerTimeout==null?Duration.ofMillis(200).toNanos():p.peerTimeout.toNanos(),sendDeadline-nanos(p))));
            if(phase==AuctionCodec.Phase.READY_ACK) assignments.forEach(a->p.ackSent.add(a.id()));
            try { var reply=peers.request(peer,p.outcome.timing()==null?READY_TOPIC:LOGICAL_READY_TOPIC,bytes,timeout).block(timeout);if(reply!=null && reply.length==1 && reply[0]==1) { p.sendResults.put(key,PlanActivation.ConfirmationReason.CONFIRMED);return true; } p.sendResults.put(key,PlanActivation.ConfirmationReason.PEER_REFUSED); }
            catch(RuntimeException unavailable) { p.sendResults.put(key,confirmationFailure(unavailable));if(!running) return false; }
            Thread.sleep(20);
        }
        return false;
    }
    private static PlanActivation.ConfirmationReason confirmationFailure(Throwable error) {
        for(Throwable cause=error;cause!=null;cause=cause.getCause()) if(cause instanceof TimeoutException) return PlanActivation.ConfirmationReason.TIMEOUT;
        return PlanActivation.ConfirmationReason.TRANSPORT_ERROR;
    }
    public Set<String> ownedFunctions() { return Set.copyOf(leases.keySet()); }
    public Mono<Boolean> drainAndRelease() {
        return Mono.fromCallable(()-> {
            if(preparing.get()!=null) return false;
            var logical=logicalReady.get();if(logical!=null && !logical.timing().expired(logical.timing().expiryDeadline())) return false;
            if(now.get().isBefore(reservedUntil.get())) return false;
            var plan=active.get();if(plan!=null && now.get().isBefore(plan.endsAt())) return false;
            if(pending.get()!=null && now.get().isBefore(pending.get().endsAt())) return false;
            for(var entry:List.copyOf(leases.entrySet())) {
                var target=leaseTargets.get(entry.getKey());
                if(target==null) return false;
                if(!control.drainAndReleaseReplicaLease(entry.getValue(),target)) return false;leases.remove(entry.getKey(),entry.getValue());leaseTargets.remove(entry.getKey());
            }
            active.set(null);pending.set(null);logicalReady.set(null);logicalEpoch.set(null);return true;
        }).subscribeOn(scheduler);
    }
}
