import jdk.jfr.consumer.*;
import java.nio.file.Path;
import java.util.*;

/** ReentrantLock parks with no nanofaas frame, grouped by their top frames outside java.util.concurrent. */
public class Unattributed {
    public static void main(String[] args) throws Exception {
        Map<String, long[]> agg = new HashMap<>();
        Map<String, String> thread = new HashMap<>();
        try (RecordingFile file = new RecordingFile(Path.of(args[0]))) {
            while (file.hasMoreEvents()) {
                RecordedEvent e = file.readEvent();
                if (!e.getEventType().getName().equals("jdk.ThreadPark")) continue;
                RecordedClass c = e.getClass("parkedClass");
                if (c == null || !c.getName().contains("ReentrantLock")) continue;
                RecordedStackTrace st = e.getStackTrace();
                if (st == null) continue;
                List<String> frames = new ArrayList<>();
                boolean app = false;
                for (RecordedFrame f : st.getFrames()) {
                    String t = f.getMethod().getType().getName();
                    if (t.startsWith("it.unimib.datai.nanofaas")) { app = true; break; }
                    if (t.startsWith("java.util.concurrent") || t.startsWith("jdk.internal.misc")) continue;
                    if (frames.size() < 4) frames.add(t.substring(t.lastIndexOf('.') + 1) + "." + f.getMethod().getName());
                }
                if (app) continue;
                String key = String.join(" < ", frames);
                long[] v = agg.computeIfAbsent(key, k -> new long[2]); v[0]++; v[1] += e.getDuration().toNanos();
                thread.putIfAbsent(key, e.getThread() == null ? "?" : e.getThread().getJavaName());
            }
        }
        agg.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue()[1], a.getValue()[1])).limit(8)
            .forEach(en -> System.out.printf("%8d %9.1f ms  [%s]%n    %s%n", en.getValue()[0], en.getValue()[1] / 1e6, thread.get(en.getKey()), en.getKey()));
    }
}
