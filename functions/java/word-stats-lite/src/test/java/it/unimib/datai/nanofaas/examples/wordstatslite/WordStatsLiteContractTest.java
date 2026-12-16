package it.unimib.datai.nanofaas.examples.wordstatslite;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WordStatsLiteContractTest {
    @Test
    @ResourceLock(Resources.LOCALE)
    @SuppressWarnings("unchecked")
    void wordNormalizationIsIndependentFromDefaultLocale() {
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            Map<String, Object> actual = (Map<String, Object>) WordStatsLite.handle(
                    Map.of("text", "INDIGO INDIGO"));
            List<Map<String, Object>> topWords = (List<Map<String, Object>>) actual.get("topWords");

            assertEquals("indigo", topWords.getFirst().get("word"));
            assertEquals(2L, topWords.getFirst().get("count"));
        } finally {
            Locale.setDefault(previous);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"correctness.json", "runtime-contract.json"})
    @SuppressWarnings("unchecked")
    void satisfiesSharedContract(String fixture) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode cases = mapper.readTree(Path.of("../..", "test-data", "word-stats", fixture).toFile()).get("cases");
        for (JsonNode contractCase : cases) {
            Object input = mapper.convertValue(contractCase.get("input"), Object.class);
            Map<String, Object> actual = (Map<String, Object>) WordStatsLite.handle(input);
            JsonNode expected = contractCase.get("expected");
            String name = contractCase.get("name").asText();
            if (expected.has("error")) {
                assertEquals(expected.get("error").asText(), actual.get("error"), name);
                continue;
            }
            assertEquals(expected.get("wordCount").asInt(), ((Number) actual.get("wordCount")).intValue(), name);
            assertEquals(expected.get("uniqueWords").asInt(), ((Number) actual.get("uniqueWords")).intValue(), name);
            assertEquals(expected.get("averageWordLength").asDouble(), ((Number) actual.get("averageWordLength")).doubleValue(), name);
            List<Map<String, Object>> topWords = (List<Map<String, Object>>) actual.get("topWords");
            assertEquals(expected.get("topWords").size(), topWords.size(), name);
            for (int i = 0; i < expected.get("topWords").size(); i++) {
                assertEquals(expected.get("topWords").get(i).get("word").asText(), topWords.get(i).get("word"), name);
                assertEquals(expected.get("topWords").get(i).get("count").asInt(), ((Number) topWords.get(i).get("count")).intValue(), name);
            }
        }
    }
}
