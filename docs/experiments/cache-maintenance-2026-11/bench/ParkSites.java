import jdk.jfr.consumer.*;
import java.nio.file.Path;
import java.util.*;

/** ReentrantLock parks grouped by thread pool and the first frame outside java.util.concurrent.locks. */
public class ParkSites {
    public static void main(String[] args) throws Exception {
        Map<String, long[]> agg = new HashMap<>();
        try (RecordingFile file = new RecordingFile(Path.of(args[0]))) {
            while (file.hasMoreEvents()) {
                RecordedEvent e = file.readEvent();
                if (!e.getEventType().getName().equals("jdk.ThreadPark")) continue;
                RecordedClass c = e.getClass("parkedClass");
                if (c == null || !c.getName().contains("ReentrantLock")) continue;
                String site = "?";
                for (RecordedFrame f : e.getStackTrace().getFrames()) {
                    String n = f.getMethod().getType().getName();
                    if (n.startsWith("java.util.concurrent.locks") || n.startsWith("jdk.internal.misc")) continue;
                    site = n + "." + f.getMethod().getName();
                    break;
                }
                String pool = e.getThread("eventThread").getJavaName().replaceAll("-?[0-9]+$", "");
                long[] v = agg.computeIfAbsent(pool + "  " + site, k -> new long[2]);
                v[0]++; v[1] += e.getDuration().toNanos();
            }
        }
        agg.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue()[1], a.getValue()[1])).limit(10)
                .forEach(en -> System.out.printf("%8d %9.1f ms  %s%n", en.getValue()[0], en.getValue()[1] / 1e6, en.getKey()));
    }
}
