package it.unimib.datai.nanofaas.examples.wordstatslite;

import it.unimib.datai.nanofaas.sdk.lite.FunctionContext;
import it.unimib.datai.nanofaas.sdk.lite.NanofaasRuntime;
import org.slf4j.Logger;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

public class WordStatsLite {
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");
    private static final Logger log = FunctionContext.getLogger(WordStatsLite.class);

    @SuppressWarnings("java:S1172") // args is required by the JVM main(String[]) contract
    public static void main(String[] args) {
        NanofaasRuntime.builder()
                .handler(request -> handle(request.input()))
                .functionName("word-stats-lite")
                .build()
                .start();
    }

    static Object handle(Object rawInput) {
        log.info("Processing word stats for execution {}", FunctionContext.getExecutionId());

        Map<?, ?> fields = rawInput instanceof Map<?, ?> map ? map : Map.of();
        Object value = rawInput instanceof String ? rawInput : fields.get("text");
        if (!(value instanceof String text) || text.isEmpty()) {
            return Map.of("error", "Field 'text' is required and must be non-empty");
        }
        double topN = fields.get("topN") instanceof Number number ? number.doubleValue() : 10;
        return analyze(text, Double.isFinite(topN) ? topN : 10);
    }

    private static Map<String, Object> analyze(String text, double topN) {
        var frequencies = new HashMap<String, Long>();
        var tokens = WORD.matcher(text);
        long count = 0;
        long length = 0;
        while (tokens.find()) {
            int[] scalars = tokens.group().codePoints().map(Character::toLowerCase).toArray();
            frequencies.merge(new String(scalars, 0, scalars.length), 1L, Long::sum);
            length += scalars.length;
            count++;
        }
        if (count == 0) {
            return Map.of("error", "No words found in input");
        }

        int limit = (int) Math.clamp(topN, 0, frequencies.size());
        var topWords = frequencies.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed()
                        .thenComparing(Map.Entry.comparingByKey(WordStatsLite::compareScalars)))
                .limit(limit)
                .map(entry -> Map.of("word", entry.getKey(), "count", entry.getValue()))
                .toList();
        long cents = (200 * length + count) / (2 * count);
        return Map.of("wordCount", count, "uniqueWords", (long) frequencies.size(),
                "topWords", topWords, "averageWordLength", cents / 100.0);
    }

    // UTF-16 code unit ordering differs from scalar order for supplementary letters.
    private static int compareScalars(String left, String right) {
        int i = 0;
        while (i < left.length() && i < right.length()) {
            int a = left.codePointAt(i);
            int b = right.codePointAt(i);
            if (a != b) return Integer.compare(a, b);
            i += Character.charCount(a);
        }
        return Integer.compare(left.length(), right.length());
    }
}
