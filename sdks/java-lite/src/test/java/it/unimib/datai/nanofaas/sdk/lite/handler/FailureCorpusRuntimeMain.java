package it.unimib.datai.nanofaas.sdk.lite.handler;

import it.unimib.datai.nanofaas.common.runtime.HandlerResponse;
import it.unimib.datai.nanofaas.sdk.lite.FunctionContext;
import it.unimib.datai.nanofaas.sdk.lite.NanofaasRuntime;

import java.time.Duration;
import java.util.Map;

/** Child-process runtime for the failure corpus: the case is the execution ID suffix. */
public final class FailureCorpusRuntimeMain {
    private FailureCorpusRuntimeMain() { }

    public static final class Unserializable {
        public String getValue() { throw new IllegalStateException("encoding fault"); }
    }

    public static void main(String[] args) {
        int maxOutput = Integer.getInteger("nanofaas.output.max.bytes");
        NanofaasRuntime runtime = NanofaasRuntime.builder().port(0).functionName("failure-contract")
                .handler(request -> {
                    String id = FunctionContext.getExecutionId();
                    System.out.println("START " + id);
                    System.out.flush();
                    if (id.endsWith("-handler-error")) throw new IllegalStateException("contract failure");
                    if (id.endsWith("-handler-timeout")) {
                        try { Thread.sleep(Duration.ofSeconds(10)); }
                        catch (InterruptedException _) { Thread.currentThread().interrupt(); }
                        return Map.of("result", "late");
                    }
                    if (id.endsWith("-output-too-large")) return "x".repeat(maxOutput);
                    if (id.endsWith("-envelope-serialization-failure"))
                        return new HandlerResponse(new Unserializable(), 201, Map.of(), null);
                    return Map.of("result", "ok");
                }).build();
        System.out.println("PORT " + runtime.getPort());
        System.out.flush();
        runtime.start();
    }
}
