import jdk.jfr.consumer.*;
import java.nio.file.Path;
import java.util.*;

/** Per run: engine and event-loop CPU (as a fraction of one of the JVM's 6 cores), GC pauses, C2 time. */
public class RunShape {
    public static void main(String[] args) throws Exception {
        for (String run : args) {
            double engine = 0, loops = 0, c2 = 0; int ne = 0, nl = 0, nc = 0;
            long gcCount = 0, gcMaxMs = 0, gcSumMs = 0, compiles = 0;
            try (RecordingFile file = new RecordingFile(Path.of("bench/" + run + "/run.jfr"))) {
                while (file.hasMoreEvents()) {
                    RecordedEvent e = file.readEvent();
                    String n = e.getEventType().getName();
                    if (n.equals("jdk.ThreadCPULoad") && e.getThread("eventThread") != null) {
                        String t = e.getThread("eventThread").getJavaName();
                        double v = 6 * 100 * (e.getFloat("user") + e.getFloat("system"));
                        if (t.equals("nanofaas-scheduler-engine")) { engine += v; ne++; }
                        else if (t.startsWith("reactor-http-epoll")) { loops += v; nl++; }
                        else if (t.startsWith("C2 CompilerThread")) { c2 += v; nc++; }
                    } else if (n.equals("jdk.GarbageCollection")) {
                        long ms = e.getDuration("sumOfPauses").toMillis(); gcCount++; gcSumMs += ms; gcMaxMs = Math.max(gcMaxMs, ms);
                    } else if (n.equals("jdk.Compilation")) compiles++;
                }
            }
            System.out.printf("%-18s engine %5.1f%%  loops avg %5.1f%%  C2 %5.1f%%  compilations %5d  GC %3d pauses sum %4d ms max %3d ms%n",
                    run, ne == 0 ? 0 : engine / ne, nl == 0 ? 0 : loops / nl, nc == 0 ? 0 : c2 / nc, compiles, gcCount, gcSumMs, gcMaxMs);
        }
    }
}
