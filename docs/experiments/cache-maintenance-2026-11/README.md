# Execution-cache maintenance off the common pool (2026-11)

The execution store's two Caffeine caches and the idempotency-key cache handed their maintenance
and removal notifications to `ForkJoinPool.commonPool()`. They now use one owned
`ForkJoinPool` with a single thread, `execution-cache-maintenance`
(`ExecutionExpiryConfiguration.executionCacheMaintenance`).

## Setup

The same VM and build as [capacity-locks-2026-11](../capacity-locks-2026-11/README.md):
- **VM:** a disposable Multipass VM with 8 vCPUs, Temurin 25 and G1.
- **Build:** the review stack with the modules `async-queue, build-metadata, concurrency-control,
  offload, runtime-config, sync-queue`.
- **Load:** `wrk -t2` on cores 6-7.
- **Order:** every comparison alternates the two builds (A B, B A, ...).

Three workloads:
- **LOCAL**: functions that answer in process. The control plane is pinned to cores 0-5 and runs
  `../capacity-locks-2026-11/bench/run.sh`, with `JFC=default` (the default JFR settings) instead
  of the lock recording. Two shapes: spread over 32 functions and a single hot function, with 64
  connections, 20 s of warm-up and 60 s measured.
- **EXTERNAL**: functions served over HTTP by an nginx echo on cores 4-5, with the control plane
  on cores 0-3 (`bench/run-ext2.sh`). This is the realistic shape: the answer arrives on a Netty
  event loop, not on the thread that dispatched.
- **Offload**: every call is offloaded (`mode: always`) to the same nginx echo, with JFR recording
  every contended lock (`bench/run-off.sh`).

Per-thread CPU comes from JFR's `jdk.ThreadCPULoad` (`bench/PoolLoad.java <jfr> <cores>`). Lock
waits come from `jdk.ThreadPark` events grouped by call site (`bench/ParkSites.java`).

This VM's throughput varies by up to ±50% from run to run under EXTERNAL load at saturation (64
connections), most likely because the host schedules the vCPUs on cores of different speed.
At 8 connections the control plane is not saturated, and runs repeat within a few per cent.

## Where the time went (before)

With LOCAL functions, five `commonPool` workers spent about 0.78 of a core, three quarters of it
in system time. That was mostly in `ForkJoinPool.signalWork` and `awaitWork`, waking and parking
each other. The cleanup itself was a small part.

The threads that submitted the work paid for it too. The scheduler thread, which is the ceiling
of the LOCAL path, spent 30-34% of its time in system calls.

Under offload, the workers spent 14 s per minute parked on Caffeine's eviction lock. Several of
them ran maintenance for the same cache at once.

## First attempt: the expiry executor

The first attempt reused the existing single-thread `execution-expiry` `ScheduledThreadPoolExecutor`.
- **LOCAL:** median throughput went from 34,384 to 43,928 requests/s spread, and from 32,396 to
  38,531 hot (`raw/local.txt`).
- **EXTERNAL:** seven pairs showed no difference (median ratio 0.99, `raw/external-stpe.txt`).
- **Offload:** the event loops waited 2.1 s per minute on that executor's queue lock (`raw/fj1-locks-and-pool-cpu.txt`).

The cause is in how Caffeine submits. It hands a maintenance run to the executor while holding
the cache's eviction lock (`scheduleDrainBuffers`), so the executor's queue lock became a convoy:
- event loops queued on it while holding a cache's eviction lock;
- the maintenance thread then waited on that eviction lock.

With LOCAL functions almost all writes come from the scheduler thread, so the convoy did not
show there.

## Change: one thread, a lock-free hand-off

A `ForkJoinPool` with parallelism 1 takes work from any thread without a lock. With one worker,
no worker wakes another, and two workers can never maintain the same cache at once.

## Result

LOCAL, requests per second (`raw/fj1.txt`):

| Shape | before | one-thread pool |
|---|---|---|
| spread, 32 functions | 28,940 / 30,257 | 55,809 / 45,809 |
| hot, 1 function | 23,680 / 31,105 | 45,264 / 50,924 |

p50 falls from 1.68-2.41 ms to 0.98-1.22 ms, and p99 from 6.2-13.4 ms to 4.6-5.5 ms.

The maintenance thread costs 0.22-0.24 of a core instead of 0.65-0.78. The scheduler thread's
system time falls from 30% to 14-18%, so it serves more requests.

EXTERNAL, 64 connections, five pairs (`raw/external-fj1.txt`):
- median 25,834 requests/s against 24,509;
- per-pair ratios 1.08, 1.47, 1.02, 0.82 and 1.46;
- p50 median 2.20 ms against 2.36 ms.

Maintenance costs 0.17 of a core instead of 0.38 (`raw/external-fj1-pool-cpu.txt`).

EXTERNAL, 8 connections, eight pairs (`raw/external-fj1-c8.txt`):

| | before | one-thread pool |
|---|---|---|
| requests/s, median | 11,932 | 12,233 (higher in 8 of 8 pairs) |
| p50, median | 634 µs | 616 µs (lower in 8 of 8 pairs) |
| p99, median | 1.46 ms | 1.57 ms |

The p99 differences per pair split four and four (mean −0.06 ms), so there is no systematic
change in the tail.

Offload, one run each: the event loops' waits on a queue lock fall back to 0.14 s per minute.
That is the expiry timers' own scheduling, the same as before the change. Maintenance costs 0.32
of a core against 0.63 (`raw/offload-pool-cpu.txt`).

## Found on the way, not changed here

- **The scheduler thread is the ceiling only for LOCAL functions.** A LOCAL dispatch completes at
  once, so the whole completion runs on the scheduler thread: caches, metrics, and waking the
  event loop that writes the answer. With EXTERNAL functions the scheduler thread uses about 0.4
  of a core, while the four event loops saturate theirs.
- **Each attempt's deadline uses the common pool's timer.** `AttemptCoordinator` sets it with
  `CompletableFuture.orTimeout`, which on JDK 25 schedules on the common pool's
  `delayScheduler` thread. Under EXTERNAL load that thread costs about 0.15 of a core, almost all
  of it system time.
- **The offload meters' global monitor (`Metrics.functionStateMonitor`) costs little.** At 25,700
  offloaded requests/s the event loops waited 0.67 s per minute on it in total, 0.3% of their
  time (`bench/Frames.java` confirms that every call went through the offload gateway).
