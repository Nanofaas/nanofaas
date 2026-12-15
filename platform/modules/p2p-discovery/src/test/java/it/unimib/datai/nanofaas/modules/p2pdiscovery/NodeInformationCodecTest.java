package it.unimib.datai.nanofaas.modules.p2pdiscovery;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.ArrayList;
import static org.assertj.core.api.Assertions.*;
import static it.unimib.datai.nanofaas.modules.p2pdiscovery.NodeInformation.*;

class NodeInformationCodecTest {
    @Test void boundsCategoryBytesAndRejectsDeepAdditiveFields() {
        var functions = java.util.stream.IntStream.range(0, 100)
                .mapToObj(i -> new FunctionInfo("fn" + i, "EXTERNAL", "x".repeat(4000), null)).toList();
        assertThat(codec.decode(codec.encode(snapshot(functions)), "a").functions().reasonCode()).isEqualTo("LIMIT_EXCEEDED");
        String json = new String(codec.encode(snapshot(List.of())), StandardCharsets.UTF_8);
        String deep = "{\"future\":" + "[".repeat(18) + "0" + "]".repeat(18) + "," + json.substring(1);
        assertThatThrownBy(() -> codec.decode(deep.getBytes(StandardCharsets.UTF_8), "a"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ResourceInfo(Double.NaN, null, null, null, null, null, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
    private final NodeInformationCodec codec = new NodeInformationCodec();

    static NodeInformation snapshot(List<FunctionInfo> functions) {
        return new NodeInformation(1, "a", Instant.EPOCH,
                new Category<>(Status.AVAILABLE, Instant.EPOCH, "catalog", "node", null, functions, 0),
                Category.disabled(), Category.disabled());
    }

    @Test void emptyAvailableIsDifferentFromDisabled() {
        NodeInformation got = codec.decode(codec.encode(snapshot(List.of())), "a");
        assertThat(got.functions().status()).isEqualTo(Status.AVAILABLE);
        assertThat(got.functions().data()).isEmpty();
        assertThat(got.images().status()).isEqualTo(Status.DISABLED);
        assertThat(got.images().data()).isNull();
    }

    @Test void rejectsIdentityMismatchVersionsAndOversizedPayloads() {
        byte[] bytes = codec.encode(snapshot(List.of()));
        assertThatThrownBy(() -> codec.decode(bytes, "b")).isInstanceOf(IllegalArgumentException.class);
        String json = new String(bytes, StandardCharsets.UTF_8).replace("\"schemaVersion\":1", "\"schemaVersion\":2");
        assertThatThrownBy(() -> codec.decode(json.getBytes(StandardCharsets.UTF_8), "a")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codec.decode(new byte[1048577], "a")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void oversizedCategoryDoesNotEraseOtherCategories() {
        List<FunctionInfo> functions = new ArrayList<>();
        for (int i = 0; i < 5001; i++) functions.add(new FunctionInfo("fn" + i, "EXTERNAL", null, null));
        NodeInformation got = codec.decode(codec.encode(snapshot(functions)), "a");
        assertThat(got.functions().reasonCode()).isEqualTo("LIMIT_EXCEEDED");
        assertThat(got.functions().data()).isNull();
        assertThat(got.images().status()).isEqualTo(Status.DISABLED);
    }

    @Test void rejectsMissingStructureAndAcceptsAdditiveFields() {
        assertThatThrownBy(() -> codec.decode("{}".getBytes(StandardCharsets.UTF_8), "a"))
                .isInstanceOf(IllegalArgumentException.class);
        String json = new String(codec.encode(snapshot(List.of())), StandardCharsets.UTF_8);
        json = "{\"futureField\":true," + json.substring(1);
        assertThat(codec.decode(json.getBytes(StandardCharsets.UTF_8), "a").nodeId()).isEqualTo("a");
    }

    /** #345: the 16,384 UTF-16-unit value limit must not depend on what the decoder read before. */
    @Test void stringValueLimitIsIndependentOfDecoderHistory() {
        String sparse = new String(codec.encode(snapshot(List.of())), StandardCharsets.UTF_8);
        java.util.function.Function<String, String> unknown = value -> "{\"future\":\"" + value + "\"," + sparse.substring(1);
        java.util.function.Function<String, String> known = value -> new String(codec.encode(snapshot(
                List.of(new FunctionInfo("fn", "EXTERNAL", value, null)))), StandardCharsets.UTF_8);
        var cases = new java.util.LinkedHashMap<String, Boolean>();
        cases.put(unknown.apply("x".repeat(16_384)), true);
        cases.put(unknown.apply("x".repeat(16_385)), false);
        cases.put(known.apply("x".repeat(16_384)), true);
        // encode() would replace an oversized category, so the over-limit value is spliced in.
        cases.put(known.apply("x".repeat(16_384)).replace("x".repeat(16_384), "x".repeat(16_385)), false);
        cases.put(known.apply("\u00e8".repeat(9_000)), true);
        cases.put(unknown.apply("\ud83d\ude00".repeat(8_192)), true);
        cases.put(unknown.apply("\ud83d\ude00".repeat(8_193)), false);
        cases.put("{\"" + "k".repeat(17_000) + "\":null," + sparse.substring(1), true);
        cases.put(sparse + " {}", false);
        var reused = new NodeInformationCodec();
        for (int warm = 0; warm < 3; warm++) {
            for (var c : cases.entrySet()) {
                byte[] bytes = c.getKey().getBytes(StandardCharsets.UTF_8);
                assertThat(accepts(new NodeInformationCodec(), bytes)).as("fresh, %s", c.getKey().length()).isEqualTo(c.getValue());
                assertThat(accepts(reused, bytes)).as("reused, %s", c.getKey().length()).isEqualTo(c.getValue());
            }
        }
    }

    private static boolean accepts(NodeInformationCodec codec, byte[] bytes) {
        try { codec.decode(bytes, "a"); return true; } catch (IllegalArgumentException e) { return false; }
    }
}
