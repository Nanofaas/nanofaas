import jdk.jfr.consumer.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

/** Contended monitor enters and lock parks, grouped by lock type and the first nanofaas frame. */
public class Agg {
    record Key(String type, String lock, String site, String pool) {}
    public static void main(String[] args) throws Exception {
        Map<Key, long[]> agg = new HashMap<>();
        long runNanos = 0; double cpuSum = 0; int cpuN = 0;
        
        try (RecordingFile file = new RecordingFile(Path.of(args[0]))) {
            while (file.hasMoreEvents()) {
                RecordedEvent e = file.readEvent();
                String name = e.getEventType().getName();
                if (name.equals("jdk.CPULoad")) { cpuSum += e.getFloat("jvmUser") + e.getFloat("jvmSystem"); cpuN++; continue; }
                String lock;
                if (name.equals("jdk.JavaMonitorEnter")) {
                    RecordedClass c = e.getClass("monitorClass"); lock = c == null ? "?" : c.getName();
                } else if (name.equals("jdk.ThreadPark")) {
                    RecordedClass c = e.getClass("parkedClass"); lock = c == null ? "-" : c.getName();
                    // Waiting for work (conditions, queues, idle pools) is not lock contention.
                    if (!lock.contains("ReentrantLock") && !lock.contains("ReentrantReadWriteLock")) continue;
                } else continue;
                String site = "(no nanofaas frame)";
                RecordedStackTrace st = e.getStackTrace();
                if (st != null) for (RecordedFrame f : st.getFrames()) {
                    String t = f.getMethod().getType().getName();
                    if (t.startsWith("it.unimib.datai.nanofaas")) { site = t.substring(t.lastIndexOf('.') + 1) + "." + f.getMethod().getName() + ":" + f.getLineNumber(); break; }
                }
                String pool = e.getThread() == null ? "?" : e.getThread().getJavaName().replaceAll("-?[0-9]+$", "");
                long[] v = agg.computeIfAbsent(new Key(name.substring(4), lock.substring(lock.lastIndexOf('.') + 1), site, pool), k -> new long[2]);
                v[0]++; v[1] += e.getDuration().toNanos();
            }
        }
        System.out.printf("avg JVM CPU load: %.1f%% of the machine%n", cpuN == 0 ? 0 : 100 * cpuSum / cpuN);
        System.out.printf("%-16s %-26s %-56s %-30s %9s %10s%n", "event", "lock", "first nanofaas frame", "thread pool", "count", "total ms");
        agg.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue()[1], a.getValue()[1])).limit(Integer.parseInt(args.length > 1 ? args[1] : "30"))
            .forEach(en -> System.out.printf("%-16s %-26s %-56s %-30s %9d %10.1f%n", en.getKey().type(), en.getKey().lock(), en.getKey().site(), en.getKey().pool(), en.getValue()[0], en.getValue()[1] / 1e6));
        long total = agg.values().stream().mapToLong(v -> v[1]).sum();
        System.out.printf("total blocked: %.1f ms across all sites%n", total / 1e6);
    }
}
