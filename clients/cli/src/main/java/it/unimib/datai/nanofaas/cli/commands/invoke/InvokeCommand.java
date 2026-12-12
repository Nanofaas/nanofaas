package it.unimib.datai.nanofaas.cli.commands.invoke;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.unimib.datai.nanofaas.cli.commands.RootCommand;
import it.unimib.datai.nanofaas.cli.http.InvocationCallResult;
import it.unimib.datai.nanofaas.cli.http.ControlPlaneHttpException;
import it.unimib.datai.nanofaas.cli.io.JsonInput;
import it.unimib.datai.nanofaas.cli.io.MetadataOptions;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.IOException;
import java.net.http.HttpHeaders;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.Map;
import java.util.List;
import java.util.concurrent.Callable;

@SuppressWarnings("java:S106") // CLI product output must go to stdout for pipes/scripts; a logger is wrong here.
@Command(name = "invoke", mixinStandardHelpOptions = true,
        description = "Invoke a function synchronously.")
public class InvokeCommand implements Callable<Integer> {

    @picocli.CommandLine.ParentCommand
    RootCommand root;

    @Parameters(index = "0", description = "Function name")
    String name;

    @Option(names = {"-d", "--data"}, required = true, description = "Request body. Use @file or @- for stdin.")
    String data;

    @Option(names = {"--timeout-ms"}, description = "X-Timeout-Ms header")
    Integer timeoutMs;

    @Option(names = {"--idempotency-key"}, description = "Idempotency-Key header")
    String idempotencyKey;

    @Option(names = {"--trace-id"}, description = "X-Trace-Id header")
    String traceId;

    @Option(names = "--metadata", paramLabel = "KEY=VALUE", description = "Request metadata (repeatable).")
    List<String> metadata;

    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    private Function<ControlPlaneHttpException, RuntimeException> failureHandler = failure -> failure;

    private Consumer<HttpHeaders> onHeaders = headers -> {};

    public void onResponseHeaders(Consumer<HttpHeaders> handler) {
        onHeaders = onHeaders.andThen(handler);
    }

    public void onFailure(Function<ControlPlaneHttpException, RuntimeException> handler) {
        this.failureHandler = handler;
    }

    @Override
    public Integer call() {
        Map<String, String> requestMetadata = MetadataOptions.parse(metadata);
        JsonNode input = JsonInput.read(data);
        InvocationRequest req = new InvocationRequest(input, requestMetadata);
        InvocationCallResult result;
        try {
            result = root.controlPlaneClient().invokeSync(name, req, idempotencyKey, traceId, timeoutMs, onHeaders);
        } catch (ControlPlaneHttpException failure) {
            throw failureHandler.apply(failure);
        }
        try {
            if (result.httpStatus() == 204) {
                System.out.println(json.writeValueAsString(Map.of("statusCode", 204)));
            } else {
                System.out.println(json.writeValueAsString(result.response()));
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to write response JSON", e);
        }
        return result.isSuccessful() ? 0 : 1;
    }
}
