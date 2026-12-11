package it.unimib.datai.nanofaas.controlplane.execution;

// T3 measures the heap retained by readable outcomes under the configured byte budget
// and the cost of freezing and weighing each output at insertion.
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplane.config.ExecutionStoreProperties;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationKind;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

public class T3MemoryBench {

    static final int OUTCOMES = 20_000;      // reduced scale: 100k x 64KB does not fit, which is the point
    static final int[] PAYLOAD_BYTES = {128, 4096, 65536};

    public static void main(String[] args) throws Exception {
        System.out.println("{");
        System.out.println("  \"bench\": \"T3MemoryBench\",");
        System.out.printf ("  \"params\": {\"outcomes\": %d},%n", OUTCOMES);
        System.out.println("  \"arms\": {");
        for (int i = 0; i < PAYLOAD_BYTES.length; i++) {
            int size = PAYLOAD_BYTES[i];
            long[] r = measure(size);
            System.out.printf("    \"payload-%dB\": {\"retained_mb\": %d, \"per_outcome_bytes\": %d, \"stored\": %d}%s%n",
                    size, r[0] / (1024 * 1024), r[1], r[2], i == PAYLOAD_BYTES.length - 1 ? "" : ",");
        }
        System.out.println("  },");
        System.out.println("  \"weigher_ns_per_call\": {");
        int[] shapes = {128, 4096, 65536};
        for (int i = 0; i < shapes.length; i++) {
            System.out.printf("    \"string-%dB\": %d,%n", shapes[i], weighCost(new String(chars(shapes[i]))));
        }
        System.out.printf("    \"map-64-entries\": %d%n", weighCost(sampleMap()));
        System.out.println("  }");
        System.out.println("}");
        System.out.flush();
        System.exit(0);
    }

    static long[] measure(int payloadBytes) throws Exception {
        ExecutionStoreProperties props = ExecutionFixtures.properties(
                Duration.ofMinutes(30), Duration.ofMinutes(30), Duration.ofMinutes(30), OUTCOMES);
        ExecutionStore store = ExecutionFixtures.store(props);
        FunctionCapacityRegistry capacity = new FunctionCapacityRegistry();
        capacity.register("fn", 1);
        char[] template = new char[payloadBytes];
        java.util.Arrays.fill(template, 'x');

        long before = usedHeap();
        for (int i = 0; i < OUTCOMES; i++) {
            // A NEW instance per outcome: reusing the same String would leave the heap
            // holding a single payload shared by all, and the measurement would say
            // large payloads cost nothing. That is the mistake this benchmark made.
            String payload = new String(template);
            // ASYNC: readableAfterFinishing, so the payload is retained.
            ExecutionRecord record = ExecutionFixtures.record("exec-" + i, task("fn", "exec-" + i), capacity);
            store.put(record);
            record.markSuccess(payload);
            store.settle(record);
        }
        long after = usedHeap();
        long stored = ExecutionFixtures.outcomesHeld(store);
        long retained = Math.max(0, after - before);
        return new long[]{retained, stored == 0 ? 0 : retained / stored, stored};
    }

    /** The cost of estimating the weight once: what every insertion pays. */
    static long weighCost(Object output) {
        Outcome outcome = outcomeWith(output);
        for (int i = 0; i < 20_000; i++) {
            OutcomeWeigher.freeze("w", outcome);
        }
        int rounds = 200_000;
        long start = System.nanoTime();
        long sink = 0;
        for (int i = 0; i < rounds; i++) {
            sink += OutcomeWeigher.freeze("w", outcome).weight();
        }
        long ns = (System.nanoTime() - start) / rounds;
        if (sink == Long.MIN_VALUE) System.out.print("");
        return ns;
    }

    static Outcome outcomeWith(Object output) {
        ExecutionRecord record = ExecutionFixtures.record("w", task("fn", "w"));
        record.markSuccess(output);
        return record.toOutcome();
    }

    static char[] chars(int n) {
        char[] c = new char[n];
        java.util.Arrays.fill(c, 'x');
        return c;
    }

    static Map<String, Object> sampleMap() {
        Map<String, Object> map = new java.util.LinkedHashMap<>();
        for (int i = 0; i < 64; i++) {
            map.put("key-" + i, "value-" + i);
        }
        return map;
    }

    static long usedHeap() throws Exception {
        for (int i = 0; i < 3; i++) {
            System.gc();
            Thread.sleep(120);
        }
        Runtime rt = Runtime.getRuntime();
        return rt.totalMemory() - rt.freeMemory();
    }

    static InvocationTask task(String fn, String id) {
        FunctionSpec spec = new FunctionSpec(fn, "img", null, Map.of(), null,
                1000, 1, 100, 0, null, ExecutionMode.LOCAL, null, null, null);
        return new InvocationTask(id, fn, spec, new InvocationRequest("p", Map.of()),
                null, null, Instant.now(), 1, InvocationKind.ASYNC);
    }
}
