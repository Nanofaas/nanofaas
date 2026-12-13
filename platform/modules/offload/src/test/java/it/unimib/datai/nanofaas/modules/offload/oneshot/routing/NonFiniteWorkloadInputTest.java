package it.unimib.datai.nanofaas.modules.offload.oneshot.routing;

import it.unimib.datai.nanofaas.executionruntimeapi.InvocationKind;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import it.unimib.datai.nanofaas.controlplaneapi.routing.OffloadContext;
import it.unimib.datai.nanofaas.executionruntimeapi.PlannedInvocationRoute;
import it.unimib.datai.nanofaas.common.model.*;
import it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotSettings;
import it.unimib.datai.nanofaas.modules.offload.oneshot.api.ServiceProfileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/** #331: an overflowed JSON number must not hash like the string "Infinity". */
class NonFiniteWorkloadInputTest {
    private static OneShotSettings calibratedFor(String canonical) {
        String hash = ServiceProfileStore.hash(canonical.getBytes(StandardCharsets.UTF_8));
        return new OneShotSettings(1, "p", "sha256:" + "a".repeat(64), "workflow-validation", true, URI.create("http://cloud:8080"),
                1, 1, Duration.ofMinutes(5), Duration.ofSeconds(20), false, Instant.EPOCH, Duration.ofSeconds(2), .1, 1,
                Map.of("f", new OneShotSettings.Function(3, OneShotHopGuardE2eTest.DIGEST, hash, .8, 1, .9, .1)));
    }

    private static PlannedInvocationRoute route(String calibratedCanonical, String workload) {
        var settings = calibratedFor(calibratedCanonical);
        var router = new PlanRouter(Optional::empty, () -> Optional.of(settings), rev -> Optional.of(settings),
                OneShotHopGuardE2eTest.peers("a", "http://a:8080", "b", "http://b:8080"), () -> 0);
        var spec = new FunctionSpec("f", "img@" + OneShotHopGuardE2eTest.DIGEST, null, null, null, null,
                null, null, null, null, ExecutionMode.DEPLOYMENT, null, null, null);
        var input = RawJson.of(workload.getBytes(StandardCharsets.UTF_8), 2, 1, 1);
        var task = new InvocationTask("request", "f", spec, new InvocationRequest(input, Map.of()), null, null,
                Instant.EPOCH, 1, InvocationKind.SYNC);
        return router.route(task, OffloadContext.none());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"v\":\"Infinity\"}|{\"v\":1e1000}",
            "{\"v\":\"-Infinity\"}|{\"v\":-1e1000}"})
    void overflowedNumberIsRejectedRatherThanMatchingAStringProfile(String profile, String workload) {
        assertThat(route(profile, workload).kind()).isEqualTo(PlannedInvocationRoute.Kind.REJECT);
    }

    @Test
    void literalInfinityStringStillMatchesItsProfile() {
        assertThat(route("{\"v\":\"Infinity\"}", "{\"v\":\"Infinity\"}").kind()).isEqualTo(PlannedInvocationRoute.Kind.REMOTE);
    }

    @Test
    void finiteNumbersKeepTheirExistingDigest() {
        assertThat(route("{\"v\":1.5}", "{\"v\":1.5}").kind()).isEqualTo(PlannedInvocationRoute.Kind.REMOTE);
    }
}
