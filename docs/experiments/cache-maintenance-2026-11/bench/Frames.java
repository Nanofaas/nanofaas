import jdk.jfr.consumer.*;
import java.nio.file.Path;
import java.util.*;

/** Share of CPU samples whose stack contains a frame matching args[1] (substring). */
public class Frames {
    public static void main(String[] args) throws Exception {
        int total = 0, hit = 0;
        Map<String, Integer> sites = new HashMap<>();
        try (RecordingFile file = new RecordingFile(Path.of(args[0]))) {
            while (file.hasMoreEvents()) {
                RecordedEvent e = file.readEvent();
                if (!e.getEventType().getName().equals("jdk.ExecutionSample")) continue;
                RecordedStackTrace st = e.getStackTrace();
                if (st == null) continue;
                total++;
                for (RecordedFrame f : st.getFrames()) {
                    String n = f.getMethod().getType().getName() + "." + f.getMethod().getName();
                    if (n.contains(args[1])) { hit++; sites.merge(n, 1, Integer::sum); break; }
                }
            }
        }
        System.out.printf("%d of %d samples (%.1f%%) contain %s%n", hit, total, 100.0 * hit / total, args[1]);
        sites.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(5)
                .forEach(en -> System.out.println("  " + en.getValue() + "  " + en.getKey()));
    }
}
