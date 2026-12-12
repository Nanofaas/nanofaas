package it.unimib.datai.nanofaas.cli.commands.invoke;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.unimib.datai.nanofaas.cli.commands.RootCommand;
import it.unimib.datai.nanofaas.cli.http.AsyncQueueClient;
import it.unimib.datai.nanofaas.cli.io.JsonInput;
import it.unimib.datai.nanofaas.cli.io.MetadataOptions;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.common.model.InvocationResponse;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.IOException;
import java.util.List;
import java.util.Map;

@SuppressWarnings("java:S106") // CLI product output must go to stdout for pipes/scripts; a logger is wrong here.
@Command(name = "enqueue", mixinStandardHelpOptions = true,
        description = "Invoke a function asynchronously.")
public class EnqueueCommand implements Runnable {

    @picocli.CommandLine.ParentCommand
    RootCommand root;

    @Parameters(index = "0", description = "Function name")
    String name;

    @Option(names = {"-d", "--data"}, required = true, description = "Request body. Use @file or @- for stdin.")
    String data;

    @Option(names = {"--idempotency-key"}, description = "Idempotency-Key header")
    String idempotencyKey;

    @Option(names = {"--trace-id"}, description = "X-Trace-Id header")
    String traceId;

    @Option(names = "--metadata", paramLabel = "KEY=VALUE", description = "Request metadata (repeatable).")
    List<String> metadata;

    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    @Override
    public void run() {
        Map<String, String> requestMetadata = MetadataOptions.parse(metadata);
        if (!root.controlPlaneClient().capabilities().asyncInvocation()) {
            throw new IllegalStateException("Asynchronous invocation is not supported by this control-plane build");
        }
        JsonNode input = JsonInput.read(data);
        InvocationRequest req = new InvocationRequest(input, requestMetadata);
        InvocationResponse resp = AsyncQueueClient.enqueue(root.controlPlaneClient(), name, req, idempotencyKey, traceId);
        try {
            System.out.println(json.writeValueAsString(resp));
        } catch (IOException e) {
            throw new IllegalStateException("Failed to write response JSON", e);
        }
    }
}
