package it.unimib.datai.nanofaas.modules.offload.oneshot.coordination;

import it.unimib.datai.nanofaas.forecastingapi.ForecastQuery;
import it.unimib.datai.nanofaas.forecastingapi.ForecastSnapshot;
import it.unimib.datai.nanofaas.modules.offload.oneshot.auction.AuctionSnapshot;
import it.unimib.datai.nanofaas.modules.offload.oneshot.auction.OneShotAuctionEngine;
import it.unimib.datai.nanofaas.modules.offload.oneshot.solver.LocalProblem;
import it.unimib.datai.nanofaas.p2papi.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** #353: time spent freezing V1 inputs must not be charged twice against the auction deadline. */
class LegacyAuctionDeadlineTest {
    private static final Instant INITIAL = Instant.parse("2026-10-04T10:00:00Z");

    @ParameterizedTest
    @ValueSource(longs = {0, 100})
    void theWindowStartLeftAfterTheFreezeStillBoundsTheAuction(long freezeMillis) {
        var wall = new AtomicReference<>(INITIAL);
        var nanos = new AtomicLong();
        var health = new ClockHealth(Duration.ofMillis(100), Duration.ofSeconds(10), wall::get);
        health.sample(Duration.ZERO, INITIAL);
        var settings = new EpochSettings(Duration.ofMillis(500), Duration.ofMillis(20), Duration.ofMillis(100), 1, 1, 4, 1, 0.1);
        // 40 ms of the window remain once the freeze returns, whatever it took.
        var windowStart = INITIAL.plusMillis(freezeMillis + 40);
        EpochInput.Factory freeze = (epoch, from, until) -> {
            wall.set(INITIAL.plusMillis(freezeMillis));
            nanos.set(Duration.ofMillis(freezeMillis).toNanos());
            var row = new LocalProblem.Function("f", 1, 1, 1, 1, 1, 0.9, 0.1, 0, 0, 0, 0);
            var forecast = new ForecastSnapshot(new ForecastQuery("edge", "f", 1, from, until),
                    ForecastSnapshot.Status.AVAILABLE, 1.0, 1, "oracle", INITIAL);
            return new EpochInput(new LocalProblem(LocalProblem.Model.LSP, 2, List.of(row)),
                    Map.of("f", new AuctionSnapshot.FunctionIdentity("image-v1", 1)), Map.of("f", forecast), 1);
        };
        try (var coordinator = new EpochCoordinator(new LocalTransport(), freeze, settings, health,
                wall::get, OneShotAuctionEngine.Options.base(), true, nanos::get)) {
            coordinator.start();
            var outcome = coordinator.prepare(1, windowStart, windowStart.plusSeconds(10)).block(Duration.ofSeconds(5));
            assertThat(outcome.status()).withFailMessage(outcome.reason()).isEqualTo(EpochOutcome.Status.FIXED_ROUNDS_COMPLETED);
        }
    }

    private static final class LocalTransport implements PeerTransport {
        public Optional<PeerEndpoint> localEndpoint() { return Optional.of(new PeerEndpoint("edge", "edge-run", URI.create("http://edge:8080"))); }
        public List<PeerEndpoint> activeNeighbors() { return List.of(); }
        public Mono<byte[]> request(String peerId, String topic, byte[] payload, Duration timeout) { return Mono.error(new AssertionError("no peers")); }
        public PeerSubscription subscribe(String topic, PeerReceiver receiver) { return () -> {}; }
    }
}
