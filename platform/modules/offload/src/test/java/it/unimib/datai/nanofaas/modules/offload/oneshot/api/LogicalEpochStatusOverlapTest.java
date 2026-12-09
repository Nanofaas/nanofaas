package it.unimib.datai.nanofaas.modules.offload.oneshot.api;

import it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochSettings;
import it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochTiming;
import it.unimib.datai.nanofaas.p2papi.*;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static it.unimib.datai.nanofaas.modules.offload.oneshot.api.LogicalEpochInitiatorTest.await;
import static org.assertj.core.api.Assertions.assertThat;

/** #333: a contiguous epoch retires a superseded catch-up STATUS request; disarm releases the rest. */
class LogicalEpochStatusOverlapTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final OneShotSettings SETTINGS = settings();

    private static OneShotSettings settings() {
        var s = OneShotConfigurationTest.config();
        // A long peer timeout keeps held STATUS replies open for the whole test.
        return new OneShotSettings(2, s.profileId(), s.environmentFingerprint(), s.purpose(), s.allowSynthetic(),
                s.cloudUri(), s.memoryCapacityMiB(), s.flowQuantum(), s.period(), s.leadTime(), true,
                s.anchor(), s.preparationBudget(), s.maxOperationalFraction(), s.burst(), s.functions(),
                new EpochSettings(Duration.ofSeconds(5), Duration.ofMinutes(5), Duration.ofSeconds(1), 100, 4, 64, 16, .1),
                s.maxSolverStates(), s.maxSolverBytes(), "session");
    }

    private static final class Transport implements PeerTransport {
        final AtomicInteger statusRequests = new AtomicInteger();
        final AtomicInteger active = new AtomicInteger();
        final List<Sinks.One<byte[]>> replies = new CopyOnWriteArrayList<>();
        PeerReceiver receiver;
        public Optional<PeerEndpoint> localEndpoint() { return Optional.of(new PeerEndpoint("b", "b-run", URI.create("http://b:8080"))); }
        public List<PeerEndpoint> activeNeighbors() { return List.of(new PeerEndpoint("a", "a-run", URI.create("http://a:8080"))); }
        public PeerSubscription subscribe(String topic, PeerReceiver r) { receiver = r; return () -> {}; }
        public Mono<byte[]> request(String peer, String topic, byte[] payload, Duration timeout) {
            var message = JSON.readValue(payload, LogicalEpochInitiator.Message.class);
            if (!message.kind().equals("STATUS_REQUEST")) return Mono.just(new byte[]{1});
            statusRequests.incrementAndGet();
            Sinks.One<byte[]> reply = Sinks.one();
            replies.add(reply);
            return reply.asMono().doOnSubscribe(s -> active.incrementAndGet()).doFinally(s -> active.decrementAndGet());
        }
    }

    private static byte[] message(String kind, long epoch) {
        var from = SETTINGS.anchor().plus(SETTINGS.period().multipliedBy(epoch));
        return JSON.writeValueAsBytes(new LogicalEpochInitiator.Message(2, kind, "session", "a", "a-run", epoch, from,
                from.plus(SETTINGS.period()), Duration.ofSeconds(20)));
    }

    @Test
    void contiguousEpochRetiresTheSupersededStatusRequestAndDisarmReleasesTheRest() throws Exception {
        var transport = new Transport();
        var prepared = new CopyOnWriteArrayList<Long>();
        var finished = new AtomicInteger();
        var initiator = new LogicalEpochInitiator(transport, () -> 0L, new LogicalEpochInitiator.Work() {
            public Mono<Boolean> prepare(long epoch, EpochTiming timing, boolean catchUp) {
                prepared.add(epoch);
                return Mono.just(false).doFinally(s -> finished.incrementAndGet());
            }
            public Mono<Void> activate(String sessionId, long epoch) { return Mono.empty(); }
        });
        initiator.start();
        initiator.arm(SETTINGS, 0, Duration.ofSeconds(20));

        assertThat(transport.receiver.onMessage("a", message("PROPOSE", 2)).block()).containsExactly((byte) 1);
        await(() -> transport.active.get() == 1);

        assertThat(transport.receiver.onMessage("a", message("PROPOSE", 0)).block()).containsExactly((byte) 1);
        await(() -> finished.get() == 1);
        assertThat(transport.active.get()).as("superseded STATUS retired").isZero();

        // A late reply to the retired request must not start a catch-up for epoch 2.
        transport.replies.getFirst().tryEmitValue(message("STATUS", 2));
        Thread.sleep(100);
        assertThat(prepared).containsExactly(0L);

        assertThat(transport.receiver.onMessage("a", message("PROPOSE", 3)).block()).containsExactly((byte) 1);
        await(() -> transport.statusRequests.get() == 2 && transport.active.get() == 1);

        initiator.disarm();
        assertThat(transport.active.get()).isZero();
        initiator.stop();
    }
}
