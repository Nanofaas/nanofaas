import jdk.jfr.consumer.*;
import java.nio.file.Path;
import java.util.*;

/** Average CPU of each thread (jdk.ThreadCPULoad), busiest first, and the sample count per thread. */
public class ThreadCpu {
    public static void main(String[] args) throws Exception {
        Map<String, double[]> load = new TreeMap<>();
        Map<String, Integer> samples = new HashMap<>();
        try (RecordingFile file = new RecordingFile(Path.of(args[0]))) {
            while (file.hasMoreEvents()) {
                RecordedEvent e = file.readEvent();
                String n = e.getEventType().getName();
                if (n.equals("jdk.ThreadCPULoad") && e.getThread("eventThread") != null) {
                    double[] v = load.computeIfAbsent(e.getThread("eventThread").getJavaName(), k -> new double[2]);
                    v[0] += e.getFloat("user") + e.getFloat("system"); v[1]++;
                } else if (n.equals("jdk.ExecutionSample") && e.getThread("sampledThread") != null) {
                    samples.merge(e.getThread("sampledThread").getJavaName(), 1, Integer::sum);
                }
            }
        }
        // ThreadCPULoad is a fraction of the whole machine; times the 8 VM cores it is a fraction of one core.
        load.entrySet().stream().sorted((a, b) -> Double.compare(b.getValue()[0] / b.getValue()[1], a.getValue()[0] / a.getValue()[1])).limit(14)
            .forEach(en -> System.out.printf("%-40s %6.1f%% of one core  samples=%d%n", en.getKey(), 800 * en.getValue()[0] / en.getValue()[1], samples.getOrDefault(en.getKey(), 0)));
    }
}
