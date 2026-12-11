package it.unimib.datai.nanofaas.controlplane.execution;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class ReleaseOnceQueuedInputLeaseTest {

    @Test
    void sequentialDoubleCloseReleasesOnce() {
        AtomicInteger releases = new AtomicInteger();
        var lease = new ReleaseOnceQueuedInputLease(releases::incrementAndGet);

        lease.close();
        lease.close();

        assertThat(releases).hasValue(1);
    }

    @Test
    void concurrentCloseFromEightThreadsReleasesOnce() throws Exception {
        AtomicInteger releases = new AtomicInteger();
        var lease = new ReleaseOnceQueuedInputLease(releases::incrementAndGet);
        int threads = 8;
        var ready = new CountDownLatch(threads);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(threads)) {
            var closes = new ArrayList<Future<?>>();
            for (int i = 0; i < threads; i++) {
                closes.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    lease.close();
                    return null;
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<?> close : closes) {
                close.get(5, TimeUnit.SECONDS);
            }
        }

        assertThat(releases).hasValue(1);
    }
}
