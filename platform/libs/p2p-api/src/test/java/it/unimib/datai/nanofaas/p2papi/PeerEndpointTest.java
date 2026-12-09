package it.unimib.datai.nanofaas.p2papi;

import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** #347: an advertised invocation port must be a TCP port. */
class PeerEndpointTest {
    @Test
    void rejectsExplicitPortsOutsideTheTcpRange() {
        assertThrows(IllegalArgumentException.class,
                () -> new PeerEndpoint("peer", "run", URI.create("http://127.0.0.1:99999/invoke")));
        assertThrows(IllegalArgumentException.class,
                () -> new PeerEndpoint("peer", "run", URI.create("https://peer:65536/invoke")));
    }

    @Test
    void acceptsTheTcpRangeAndAnOmittedPort() {
        for (String uri : new String[]{"http://127.0.0.1:65535/invoke", "http://peer:1/", "http://peer/invoke", "https://peer/invoke"}) {
            assertDoesNotThrow(() -> new PeerEndpoint("peer", "run", URI.create(uri)));
        }
    }
}
