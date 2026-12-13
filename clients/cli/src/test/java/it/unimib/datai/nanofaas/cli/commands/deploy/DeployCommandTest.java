package it.unimib.datai.nanofaas.cli.commands.deploy;

import it.unimib.datai.nanofaas.cli.commands.RootCommand;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import picocli.CommandLine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class DeployCommandTest {

    private MockWebServer server;

    @TempDir
    Path tmp;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdown();
    }

    @ParameterizedTest
    @MethodSource("invalidFunctionYamls")
    void deployWithInvalidFunctionExitsNonZero(String yaml) throws Exception {
        Path fn = tmp.resolve("function.yaml");
        Files.writeString(fn, yaml);

        RootCommand root = new RootCommand();
        CommandLine cli = new CommandLine(root);

        int exit = cli.execute(
                "--endpoint", server.url("/").toString(),
                "deploy", "-f", fn.toString()
        );
        assertThat(exit).isNotZero();
    }

    /** Cases: deployWithMissingImageExitsNonZero, deployWithBlankImageExitsNonZero, deployWithMissingBuildSpecExitsNonZero. */
    private static Stream<String> invalidFunctionYamls() {
        // case 1: no image, only x-cli build context
        String missingImage = """
                name: echo
                x-cli:
                  build:
                    context: .
                """;
        // case 2: blank image, with build context
        String blankImage = """
                name: echo
                image: "  "
                x-cli:
                  build:
                    context: .
                """;
        // case 3: image, but no x-cli build spec
        String missingBuildSpec = """
                name: echo
                image: registry.example/echo:1
                """;
        return Stream.of(missingImage, blankImage, missingBuildSpec);
    }

    @Test
    void deployWithMissingFileExitsNonZero() {
        RootCommand root = new RootCommand();
        CommandLine cli = new CommandLine(root);

        int exit = cli.execute(
                "--endpoint", server.url("/").toString(),
                "deploy", "-f", tmp.resolve("nonexistent.yaml").toString()
        );
        assertThat(exit).isNotZero();
    }

    @Tag("docker-deploy")
    @Test
    void deployDockerBuildFailsExitsNonZero() throws Exception {
        // Create function YAML with valid image and build spec pointing to empty context
        Path ctx = tmp.resolve("ctx");
        Files.createDirectories(ctx);
        // No Dockerfile → docker buildx will fail

        Path fn = tmp.resolve("function.yaml");
        Files.writeString(fn, """
                name: echo
                image: nanofaas-test/echo:test
                x-cli:
                  build:
                    context: %s
                    push: false
                """.formatted(ctx));

        RootCommand root = new RootCommand();
        CommandLine cli = new CommandLine(root);

        int exit = cli.execute(
                "--endpoint", server.url("/").toString(),
                "deploy", "-f", fn.toString()
        );
        // docker buildx fails → exit non-zero
        assertThat(exit).isNotZero();
    }

    @Tag("docker-deploy")
    @Test
    void deploySuccessRegistersFunction() throws Exception {
        // Create minimal Dockerfile that builds instantly
        Path ctx = tmp.resolve("build-ctx");
        Files.createDirectories(ctx);
        Files.writeString(ctx.resolve("Dockerfile"), "FROM scratch\n");

        Path fn = tmp.resolve("function.yaml");
        Files.writeString(fn, """
                name: echo
                image: nanofaas-test-deploy:latest
                x-cli:
                  build:
                    context: %s
                    dockerfile: %s/Dockerfile
                    push: false
                """.formatted(ctx, ctx));

        // register -> 201 created
        server.enqueue(new MockResponse()
                .setResponseCode(201)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"name\":\"echo\",\"image\":\"nanofaas-test-deploy:latest\"}"));

        RootCommand root = new RootCommand();
        CommandLine cli = new CommandLine(root);

        int exit = cli.execute(
                "--endpoint", server.url("/").toString(),
                "deploy", "-f", fn.toString()
        );
        assertThat(exit).isZero();

        RecordedRequest req = server.takeRequest();
        assertThat(req.getMethod()).isEqualTo("POST");
        assertThat(req.getPath()).isEqualTo("/v1/functions");
        assertThat(req.getBody().readUtf8()).contains("\"name\":\"echo\"");
    }

    /** #346: a container-local server must not pull a tag that exists only in the local store. */
    @Tag("docker-deploy")
    @Test
    void localImageDeployRegistersTheBuildsImmutableId() throws Exception {
        Path ctx = tmp.resolve("local-ctx");
        Files.createDirectories(ctx);
        Files.writeString(ctx.resolve("Dockerfile"), "FROM scratch\nLABEL probe=local-image\n");
        Path fn = tmp.resolve("function.yaml");
        Files.writeString(fn, """
                name: echo
                image: nanofaas-test-local:latest
                executionMode: DEPLOYMENT
                x-cli:
                  build:
                    context: %s
                    dockerfile: %s/Dockerfile
                    push: false
                """.formatted(ctx, ctx));
        server.enqueue(new MockResponse().setResponseCode(201)
                .addHeader("Content-Type", "application/json").setBody("{\"name\":\"echo\"}"));

        int exit = new CommandLine(new RootCommand()).execute(
                "--endpoint", server.url("/").toString(), "deploy", "-f", fn.toString(), "--local-image");

        assertThat(exit).isZero();
        assertThat(server.takeRequest().getBody().readUtf8())
                .containsPattern("\"image\":\"sha256:[0-9a-f]{64}\"");
    }

    @ParameterizedTest
    @MethodSource("localImageIneligibleYamls")
    void localImageRefusesAPushOrANonDeploymentFunctionBeforeBuilding(String yaml) throws Exception {
        Path fn = tmp.resolve("function.yaml");
        Files.writeString(fn, yaml.formatted(tmp.resolve("missing-context")));

        int exit = new CommandLine(new RootCommand()).execute(
                "--endpoint", server.url("/").toString(), "deploy", "-f", fn.toString(), "--local-image");

        assertThat(exit).isNotZero();
        assertThat(server.getRequestCount()).isZero();
    }

    private static Stream<String> localImageIneligibleYamls() {
        return Stream.of("""
                name: echo
                image: nanofaas-test-local:latest
                x-cli:
                  build:
                    context: %s
                    push: true
                """, """
                name: echo
                image: nanofaas-test-local:latest
                executionMode: EXTERNAL
                endpointUrl: http://127.0.0.1:1/invoke
                x-cli:
                  build:
                    context: %s
                    push: false
                """);
    }

    @Tag("docker-deploy")
    @Test
    void deployOn409ChangedImageRequiresReplace() throws Exception {
        Path ctx = tmp.resolve("build-ctx2");
        Files.createDirectories(ctx);
        Files.writeString(ctx.resolve("Dockerfile"), "FROM scratch\n");

        Path fn = tmp.resolve("function.yaml");
        Files.writeString(fn, """
                name: echo
                image: nanofaas-test-deploy2:latest
                x-cli:
                  build:
                    context: %s
                    dockerfile: %s/Dockerfile
                    push: false
                """.formatted(ctx, ctx));

        // 1) register → 409 conflict
        server.enqueue(new MockResponse().setResponseCode(409));
        // 2) GET → different image
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"name\":\"echo\",\"image\":\"nanofaas-test-deploy2:OLD\"}"));

        RootCommand root = new RootCommand();
        CommandLine cli = new CommandLine(root);

        int exit = cli.execute(
                "--endpoint", server.url("/").toString(),
                "deploy", "-f", fn.toString()
        );
        assertThat(exit).isNotZero();

        // POST + GET only; no DELETE/re-POST
        assertThat(server.getRequestCount()).isEqualTo(2);
        RecordedRequest r1 = server.takeRequest();
        assertThat(r1.getMethod()).isEqualTo("POST");
        RecordedRequest r2 = server.takeRequest();
        assertThat(r2.getMethod()).isEqualTo("GET");
    }

    @Tag("docker-deploy")
    @Test
    void deployOn409ChangedImageWithReplaceDeletesThenPosts() throws Exception {
        Path ctx = tmp.resolve("build-ctx2b");
        Files.createDirectories(ctx);
        Files.writeString(ctx.resolve("Dockerfile"), "FROM scratch\n");

        Path fn = tmp.resolve("function.yaml");
        Files.writeString(fn, """
                name: echo
                image: nanofaas-test-deploy2b:latest
                x-cli:
                  build:
                    context: %s
                    dockerfile: %s/Dockerfile
                    push: false
                """.formatted(ctx, ctx));

        // 1) register → 409 conflict
        server.enqueue(new MockResponse().setResponseCode(409));
        // 2) GET → different image
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"name\":\"echo\",\"image\":\"nanofaas-test-deploy2b:OLD\"}"));
        // 3) DELETE → 204
        server.enqueue(new MockResponse().setResponseCode(204));
        // 4) register → 201
        server.enqueue(new MockResponse()
                .setResponseCode(201)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"name\":\"echo\",\"image\":\"nanofaas-test-deploy2b:latest\"}"));

        RootCommand root = new RootCommand();
        CommandLine cli = new CommandLine(root);

        int exit = cli.execute(
                "--endpoint", server.url("/").toString(),
                "deploy", "--replace", "-f", fn.toString()
        );
        assertThat(exit).isZero();

        assertThat(server.getRequestCount()).isEqualTo(4);
        RecordedRequest r1 = server.takeRequest();
        assertThat(r1.getMethod()).isEqualTo("POST");
        RecordedRequest r2 = server.takeRequest();
        assertThat(r2.getMethod()).isEqualTo("GET");
        RecordedRequest r3 = server.takeRequest();
        assertThat(r3.getMethod()).isEqualTo("DELETE");
        RecordedRequest r4 = server.takeRequest();
        assertThat(r4.getMethod()).isEqualTo("POST");
    }

    @Tag("docker-deploy")
    @Test
    void deployOn409SameSpecSkipsReplace() throws Exception {
        Path ctx = tmp.resolve("build-ctx3");
        Files.createDirectories(ctx);
        Files.writeString(ctx.resolve("Dockerfile"), "FROM scratch\n");

        Path fn = tmp.resolve("function.yaml");
        Files.writeString(fn, """
                name: echo
                image: nanofaas-test-deploy3:latest
                x-cli:
                  build:
                    context: %s
                    dockerfile: %s/Dockerfile
                    push: false
                """.formatted(ctx, ctx));

        // 1) register → 409
        server.enqueue(new MockResponse().setResponseCode(409));
        // 2) GET → same spec
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""
                        {"name":"echo","image":"nanofaas-test-deploy3:latest",
                         "requestedExecutionMode":"DEPLOYMENT","effectiveExecutionMode":"DEPLOYMENT",
                         "runtimeMode":"HTTP"}
                        """));

        RootCommand root = new RootCommand();
        CommandLine cli = new CommandLine(root);

        int exit = cli.execute(
                "--endpoint", server.url("/").toString(),
                "deploy", "-f", fn.toString()
        );
        assertThat(exit).isZero();

        // Only POST + GET, no DELETE or re-POST
        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Tag("docker-deploy")
    @Test
    void deployOn409NullGetRetries() throws Exception {
        Path ctx = tmp.resolve("build-ctx4");
        Files.createDirectories(ctx);
        Files.writeString(ctx.resolve("Dockerfile"), "FROM scratch\n");

        Path fn = tmp.resolve("function.yaml");
        Files.writeString(fn, """
                name: echo
                image: nanofaas-test-deploy4:latest
                x-cli:
                  build:
                    context: %s
                    dockerfile: %s/Dockerfile
                    push: false
                """.formatted(ctx, ctx));

        // 1) register → 409
        server.enqueue(new MockResponse().setResponseCode(409));
        // 2) GET → 404 (null)
        server.enqueue(new MockResponse().setResponseCode(404));
        // 3) retry register → 201
        server.enqueue(new MockResponse()
                .setResponseCode(201)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"name\":\"echo\",\"image\":\"nanofaas-test-deploy4:latest\"}"));

        RootCommand root = new RootCommand();
        CommandLine cli = new CommandLine(root);

        int exit = cli.execute(
                "--endpoint", server.url("/").toString(),
                "deploy", "-f", fn.toString()
        );
        assertThat(exit).isZero();

        assertThat(server.getRequestCount()).isEqualTo(3);
    }
}
