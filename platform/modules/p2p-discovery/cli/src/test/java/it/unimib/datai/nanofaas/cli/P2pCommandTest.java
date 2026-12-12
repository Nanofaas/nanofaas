package it.unimib.datai.nanofaas.cli;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

import static org.assertj.core.api.Assertions.assertThat;

class P2pCommandTest {
    private MockWebServer server;
    private ByteArrayOutputStream out;
    private ByteArrayOutputStream err;
    private PrintStream previousOut;
    private PrintStream previousErr;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        out = new ByteArrayOutputStream();
        err = new ByteArrayOutputStream();
        previousOut = System.out;
        previousErr = System.err;
        System.setOut(new PrintStream(out));
        System.setErr(new PrintStream(err));
    }

    @AfterEach
    void tearDown() throws Exception {
        System.setOut(previousOut);
        System.setErr(previousErr);
        server.shutdown();
    }

    @Test
    void exposesOfflineHelpForAllPublicOperations() {
        int exitCode = NanofaasCli.commandLine().execute("p2p", "--help");

        assertThat(exitCode).isZero();
        assertThat(out.toString()).contains("peers", "state", "information", "config", "overrides");
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void listsPeersAndRequestsExactEndpoint() throws Exception {
        server.enqueue(json("[{\"id\":\"node-a\",\"mode\":\"AUTO\"}]"));

        int exitCode = execute("p2p", "peers", "list");

        assertThat(exitCode).isZero();
        assertThat(out.toString()).contains("node-a");
        assertRequest("GET", "v1/admin/p2p/peers", null);
    }

    @Test
    void readsAndChangesState() throws Exception {
        server.enqueue(json("{\"state\":\"ACTIVE\"}"));
        assertThat(execute("p2p", "state", "get")).isZero();
        assertRequest("GET", "v1/admin/p2p/state", null);

        server.enqueue(json("{\"state\":\"ISOLATED\"}"));
        assertThat(execute("p2p", "state", "set", "ISOLATED")).isZero();
        assertRequest("PUT", "v1/admin/p2p/state", "{\"state\":\"ISOLATED\"}");
    }

    @Test
    void readsLocalAndRemoteInformationWithEncodedPeerId() throws Exception {
        server.enqueue(json("{\"nodeId\":\"local\"}"));
        assertThat(execute("p2p", "information")).isZero();
        assertRequest("GET", "v1/admin/p2p/information", null);

        server.enqueue(json("{\"nodeId\":\"peer/a\",\"state\":\"CURRENT\"}"));
        assertThat(execute("p2p", "information", "peer", "peer/a")).isZero();
        assertRequest("GET", "v1/admin/p2p/peers/peer%2Fa/information", null);
    }

    @Test
    void changesPeerModeAndPatchesConfig() throws Exception {
        server.enqueue(json("{\"id\":\"node a\",\"mode\":\"FORCE_ACTIVE\"}"));
        assertThat(execute("p2p", "peers", "mode", "node a", "FORCE_ACTIVE")).isZero();
        assertRequest("PUT", "v1/admin/p2p/peers/node%20a", "{\"mode\":\"FORCE_ACTIVE\"}");

        server.enqueue(json("{\"effective\":{\"maxNeighbors\":4},\"overrides\":{}}"));
        assertThat(execute("p2p", "config", "patch", "{\"maxNeighbors\":4}")).isZero();
        assertRequest("PATCH", "v1/admin/p2p/config", "{\"maxNeighbors\":4}");
    }

    @Test
    void getsAndClearsConfigOverrides() throws Exception {
        server.enqueue(json("{\"effective\":{},\"overrides\":{}}"));
        assertThat(execute("p2p", "config", "get")).isZero();
        assertRequest("GET", "v1/admin/p2p/config", null);

        server.enqueue(json("{\"effective\":{},\"overrides\":{}}"));
        assertThat(execute("p2p", "overrides", "clear")).isZero();
        assertRequest("DELETE", "v1/admin/p2p/overrides", null);
    }

    @Test
    void reportsDisabledAdminApiClearly() {
        server.enqueue(new MockResponse().setResponseCode(404).setBody("not found"));

        int exitCode = execute("p2p", "state", "get");

        assertThat(exitCode).isEqualTo(1);
        assertThat(err.toString()).contains("P2P", "disabled");
        assertThat(out.size()).isZero();
    }

    private int execute(String... args) {
        String[] fullArgs = new String[args.length + 2];
        fullArgs[0] = "--endpoint";
        fullArgs[1] = server.url("/").toString();
        System.arraycopy(args, 0, fullArgs, 2, args.length);
        return NanofaasCli.commandLine().execute(fullArgs);
    }

    private MockResponse json(String body) {
        return new MockResponse().setResponseCode(200).addHeader("Content-Type", "application/json").setBody(body);
    }

    private void assertRequest(String method, String path, String body) throws Exception {
        RecordedRequest request = server.takeRequest();
        assertThat(request.getMethod()).isEqualTo(method);
        assertThat(request.getPath()).isEqualTo("/" + path);
        if (body == null) {
            assertThat(request.getBodySize()).isZero();
        } else {
            assertThat(request.getBody().readUtf8()).isEqualTo(body);
        }
    }
}
