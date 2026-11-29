# Capacity-path locks under load (2026-11)

The core review (point 3) left one question open: every synchronous invocation crosses several
locks shared by all functions on its way through admission. Do they cost anything at a real load,
and is changing them worth it? This campaign measures before deciding.

## Method

- A disposable Multipass VM, Ubuntu 24.04, 8 vCPUs, 10 GiB. The control plane is pinned to
  cores 0-5 (`taskset`), `wrk` to cores 6-7.
- The control plane is built from the review stack with the default modules minus
  `k8s-deployment-provider` (it needs a cluster) and `autoscaler` (it does not start without a
  deployment provider, see below): `async-queue, build-metadata, concurrency-control, offload,
  runtime-config, sync-queue`. Temurin 25, `-Xms2g -Xmx4g`, G1.
- LOCAL functions (`concurrency: 64`), so the measurement is the control plane alone.
  Two shapes: **spread**, 32 functions, and **hot**, a single function. `wrk -t2 -c64`, 20 s of
  warm-up, then 60 s measured.
- During the measured window JFR records every contended monitor enter and every park on a lock
  (`jdk.JavaMonitorEnter` and `jdk.ThreadPark` at a 0 ms threshold); `bench/Agg.java` groups them
  by lock, first nanofaas frame and thread pool. JFR stays on in both arms, so the comparison is
  fair, but absolute throughput is somewhat lower than without it.
- `bench/run.sh <label> <functions> <connections> <seconds>` runs one measurement; `JAR=` picks
  the build.

## Where the time went (before)

The ceiling is one thread, `nanofaas-scheduler-engine`: it is busy all of the time, working
(~80%) or blocked on a lock, while the six Netty event loops are ~37% busy and the cores ~33%
idle. Every lock that thread waits on is throughput lost.

Seconds blocked in the 60 s window:

| Lock | engine thread, spread / hot | event loops, spread / hot |
|---|---|---|
| `WaiterCapacity` global lock | 0.5 / **3.0** | 1.7 / **9.1** |
| per-function entry lock, `activeGeneration` / `state` reads | 0.06 / **2.0** | 0.35 / **3.0** |
| per-function entry lock, `withActiveGeneration` (admission fence) | ~0 / 0.2 | 0.03 / 1.1 |
| `ResourceQuota` monitors | 0.4 / ~0 | 1.2 / ~0 |
| `FunctionApplicationState` | — | 0.07 / 0.01 |
| `SchedulerEngine` monitor | 2 / 6 | 5.1 / 16.5 |

With one hot function the engine thread spent ~18% of its time blocked; spread over 32 functions,
~5%.

## Change

- `WaiterCapacity` no longer has a global lock: the retained waiters are a `ConcurrentHashMap`,
  and `close()` fences admission through a volatile flag read before and after a waiter is
  published (a waiter published after the drain sees the flag and withdraws).
- `FunctionCapacityRegistry.activeGeneration` and `state` read a volatile published state instead
  of taking the per-function lock. They were reads already, stale the moment they returned;
  what acquires on a generation still re-checks it under the lock (`withActiveGeneration`).
  `state` is also what the scheduler's readiness predicate reads inside its gate on every
  selection, so the gate is held for less time.
- The quota monitors and `FunctionApplicationState` are left as they are: they cost too little to
  be worth more complex code.

## Result

Requests per second, alternating the two builds (`raw/throughput.txt`):

| Shape | before | after |
|---|---|---|
| hot, 1 function (5 runs each) | median 24,031 (20,158-24,661) | median 30,920 (23,968-31,908) |
| spread, 32 functions (2 runs each) | 31,592 / 32,275 | 31,745 / 31,799 |

Blocked time with one hot function, mean of the first two runs per arm: engine thread ~11 s → ~4 s,
event loops ~29 s → ~9 s. The scheduler's own monitor waits fell with it (event loops
`SchedulerEngine.enqueue` ~16 s → ~3.4 s), because the gate no longer waits on the entry lock.
What is left is the entry lock inside `withActiveGeneration`, the fence that admission needs.

A single hot function now runs as fast as 32 functions; spread throughput is unchanged, as the
engine thread was hardly blocked there. One "after" run of five stayed at 24k: run-to-run JVM
variance (same engine CPU, fewer requests served), which is why the comparison uses five runs.

## Found on the way, not changed here

- The engine thread is the ceiling of the synchronous path, and its monitor is still the largest
  application lock (scheduler, review point 6).
- Caffeine's maintenance (`BoundedLocalCache.performCleanUp`) keeps five `ForkJoinPool.commonPool`
  workers at ~20% of a core each, 25-30 s parked on its eviction lock per minute: the
  execution-store caches under a write per invocation.
- The `autoscaler` module fails to start without a managed deployment provider: it requires a
  `DeploymentWakeUpControl` bean that only the managed orchestration defines. Same on `main`.
