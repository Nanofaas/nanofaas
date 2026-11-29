import jdk.jfr.consumer.*;
import java.nio.file.Path;
import java.util.*;

/** Average user and system CPU per thread pool, in cores. args[1]: the cores the JVM was pinned to (default 6). */
public class PoolLoad {
    public static void main(String[] args) throws Exception {
        int cores = args.length > 1 ? Integer.parseInt(args[1]) : 6;
        Map<String, double[]> byPool = new TreeMap<>();
        Map<String, Set<String>> threads = new HashMap<>();
        try (RecordingFile file = new RecordingFile(Path.of(args[0]))) {
            while (file.hasMoreEvents()) {
                RecordedEvent e = file.readEvent();
                if (!e.getEventType().getName().equals("jdk.ThreadCPULoad") || e.getThread("eventThread") == null) continue;
                String name = e.getThread("eventThread").getJavaName();
                String pool = name.replaceAll("-?[0-9]+$", "");
                double[] v = byPool.computeIfAbsent(pool, k -> new double[3]);
                v[0] += cores * 100 * e.getFloat("user"); v[1] += cores * 100 * e.getFloat("system"); v[2]++;
                threads.computeIfAbsent(pool, k -> new HashSet<>()).add(name);
            }
        }
        byPool.forEach((pool, v) -> {
            int n = threads.get(pool).size();
            double samplesPerThread = v[2] / n;
            System.out.printf("%-36s threads %2d  user %6.1f%%  system %6.1f%% (sum over threads, of one core)%n",
                    pool, n, v[0] / samplesPerThread, v[1] / samplesPerThread);
        });
    }
}
