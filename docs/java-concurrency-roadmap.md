# Java Advanced Concurrency Roadmap (using ToyKV)

A step-by-step path for applying advanced concurrency patterns to ToyKV, with every change **measured** and **profiled**. Concurrency changes are easy to get wrong and easy to believe are faster. Each step therefore follows the same loop: write a hypothesis, measure a baseline, change one thing, test for correctness, measure again, profile to confirm *why*.

Each step teaches **one thing**, has **one task**, and ends with a **done when** check. Do the steps in order.

Related: [benchmarking roadmap](java-benchmarking-roadmap.md) (workloads W1 to W5, JMH, notebook template), [profiling roadmap](java-profiling-roadmap.md) (JFR, flame graphs), [debugging roadmap](java-debugging-roadmap.md), [bitcask roadmap](bitcask-roadmap.md), [raft roadmap](raft-roadmap.md).

## Rules

1. One step at a time. Do not read ahead.
2. Correctness first. A faster store that loses a write is a failure. Run the stress test (Step 0.2) after every change.
3. One change per measurement. Keep each step on its own git branch or commit so you can revert and compare.
4. Anything marked *(hypothesis)* is a guess from reading the code. Test it before believing it.
5. Write results in `docs/perf-log.md` using the template in the benchmarking roadmap. Add a row for each step to the [results table](#results-table) at the end.

## Where things are in ToyKV

| Place | Current concurrency behavior |
| :--- | :--- |
| `Bitcask.put` / `delete` | Take `synchronized (writeLock)`, append, update `keyDir`, then `active.sync()` (fsync) **inside the lock**. |
| `Bitcask.get` | No lock. Reads `keyDir`, then `segments`. Retries on `ClosedChannelException` if compaction closed the segment. |
| `Bitcask.runCompaction` | Three phases. Phase 1 and 3 hold `writeLock`. Phase 2 copies live records without a lock. `compactionLock` allows one compaction at a time. |
| `Bitcask.install` | Repoints `keyDir` entries after compaction and closes the old segments. |
| `segments`, `keyDir` | `ConcurrentHashMap`. `active` is a plain field guarded by `writeLock`. `closing` is `volatile`. |
| `KvHandler.replicate` | Sends to each peer one after another with a blocking `http.send`. |
| `App` | `HttpServer` with `newVirtualThreadPerTaskExecutor()`. No limit on concurrent requests. |

Environment: Java 25, Maven, Linux. Log level comes from `TOYKV_LOG_LEVEL`. Data is in `data/<port>/`.

## Contents

- [Concepts](#concepts)
- [Part 0: Safety net and baseline](#part-0-safety-net-and-baseline)
- [Part 1: Reader safety (segment lifetime)](#part-1-reader-safety-segment-lifetime)
- [Part 2: Write path (locks, group commit, single writer)](#part-2-write-path-locks-group-commit-single-writer)
- [Part 3: Compaction](#part-3-compaction)
- [Part 4: Network and load control](#part-4-network-and-load-control)
- [Part 5: Wrap up](#part-5-wrap-up)
- [Results table](#results-table)
- [Pitfalls](#pitfalls)
- [Tools to install](#tools-to-install-as-you-reach-them)
- [References](#references)

---

## Concepts

Read once. Come back when a result surprises you.

### Safety, liveness, performance
- **Safety:** nothing bad happens (no lost write, no stale read after a delete, no corrupt file).
- **Liveness:** something good eventually happens (no deadlock, no starvation).
- **Performance:** how much work gets done and how long each operation waits.

Concurrency work trades the third against the first two. Test the first two before you look at the third.

### Contention vs. serialization
Throughput stops scaling for two different reasons. **Contention** means threads fight over a lock (they park and wake up, which costs CPU). **Serialization** means the work is inherently one at a time (one disk, one fsync). Profiling tells them apart: contention shows as lock-wait events in JFR, serialization shows as threads waiting on I/O.

### Latency vs. throughput
Batching (group commit) raises throughput and can raise single-request latency slightly. Always record both p50/p99 and ops/s.

### The Java memory model in one paragraph
A write by one thread is only guaranteed visible to another if there is a *happens-before* edge between them: a `synchronized` exit and enter on the same monitor, a `volatile` write and read, a lock unlock and lock, `Thread.start` / `join`, or a `ConcurrentHashMap` put followed by a get. `VarHandle` and `AtomicReference` give the same guarantees. Without an edge, a reader may see stale or partly built data.

### Virtual threads
Virtual threads are cheap, so blocking is fine. They do not make a lock faster. They can **pin** their carrier thread when blocked inside `synchronized` (mostly fixed in Java 24+, but still worth checking) or in native/file I/O. Pinning shows up in JFR as `jdk.VirtualThreadPinned`.

### Correctness tools
| Tool | What it finds |
| :--- | :--- |
| Stress test (Step 0.2) | Lost writes, stale reads, exceptions under load. Cannot prove absence of bugs. |
| `jcstress` | Visibility and ordering bugs in small, isolated code. |
| Thread dump (`jcmd <pid> Thread.print`) | Deadlocks and who holds which lock. |
| JFR (`jdk.JavaMonitorEnter`, `jdk.ThreadPark`) | Where threads wait. |

---

## Part 0: Safety net and baseline

Do not touch production code until this part is done.

### Step 0.1: Record your machine and set up the perf log
**Learn:** results only mean something with the hardware attached.
**Do:** note CPU model and core count, RAM, disk type and filesystem for `data/`, Java version, and kernel. Create `docs/perf-log.md` from the template if it does not exist.
**Done when:** the first perf-log entry contains the machine description. Core count matters most here, because contention only appears with several cores.

### Step 0.2: Write a concurrency stress test
**Learn:** a test that hammers the store from many threads is your safety net for every later step.
**Do:** add `BitcaskConcurrencyTest` with:
- N writer threads. Each writer owns a disjoint set of keys and writes increasing version numbers (`key -> "v<n>"`).
- M reader threads that `get` random keys and assert the version they see never goes **backwards** for a key (per-key monotonic reads).
- A compaction thread that calls `compact()` in a loop.
- A deleter that deletes and re-puts some keys.
- At the end: close, reopen, and assert every key holds its **last acknowledged** version.
- Run on virtual threads and with a fixed seed so failures replay.

**Done when:** the test passes 20 times in a row on the current code, and fails when you deliberately break something (for example, remove the `ClosedChannelException` retry in `get`). A test you have never seen fail is not a safety net.

### Step 0.3: Baseline macro numbers
**Learn:** where the current code stands.
**Do:** following the benchmarking roadmap, run W1, W2, W3 and W4 with 1, 8, 32 and 128 connections. Three runs each. Record throughput, p50, p99, p99.9. Use `data/` on the real disk and again on tmpfs. Keep these as the **baseline**.
**Done when:** the baseline is in the perf log with the git commit hash.

### Step 0.4: Add a JMH module for the store
**Learn:** HTTP overhead hides store behavior. Microbenchmarks isolate it.
**Do:** add JMH (see Part 2 of the benchmarking roadmap) with `Bitcask` benchmarks that use `@State(Scope.Benchmark)` and `@Threads` of 1, 2, 4, 8 and `Runtime.availableProcessors()`:
- `put` on distinct keys.
- `get` on a preloaded set.
- A mixed 90/10 read/write group via `@Group` with `@GroupThreads`.

Use a `@Param` for the sync policy only if you add one in Step 2.3.
**Done when:** you have a baseline table of ops/s per thread count for each benchmark.

### Step 0.5: Baseline profile
**Learn:** what the current bottleneck is, before you guess.
**Do:** record a 60 s JFR file during W1 at 32 connections and one during W3. Open both in JDK Mission Control. Note the top events for `jdk.JavaMonitorEnter`, `jdk.ThreadPark`, `jdk.FileForce`, `jdk.VirtualThreadPinned`.
**Done when:** you can state in one sentence where threads spend their time in W1. *(hypothesis)* They wait on `writeLock` while another thread is inside `FileChannel.force`.

---

## Part 1: Reader safety (segment lifetime)

Goal: remove the exception-driven retry in `Bitcask.get` and make segment lifetime explicit.

### Step 1.1: Reference-counted segments
**Learn:** a segment must not be closed while a reader is using it. Reference counting (a simple form of RCU or epoch reclamation) makes that deterministic.
**Do:** in `Segment`, add `tryAcquire()` and `release()` backed by an `AtomicInteger`. A segment starts with count 1 (owned by the store). `retire()` drops the store's reference. The file closes when the count reaches 0. `tryAcquire` must fail (return false) once the count hit 0, using a CAS loop (`compareAndSet`) so it never resurrects a closed segment. In `get`, acquire, read, release in a `finally`.
**Done when:** unit tests cover acquire after retire, concurrent acquire/release, and a release that triggers close exactly once. The stress test from Step 0.2 still passes 20 times.

### Step 1.2: Use it in compaction and keep the retry only as a fallback
**Do:** make `install` call `retire()` instead of `close()` on input segments. In `get`, if `tryAcquire` fails, re-read `keyDir` (the entry must have changed) and loop. Remove the `ClosedChannelException` path, or keep it only to turn a real bug into a clear error.
**Done when:** the stress test passes 20 times. With the log level at `DEBUG`, the "retrying" message appears (compaction raced a reader) and no `ClosedChannelException` is ever thrown.

### Step 1.3: Measure the cost on the read path
**Learn:** two extra atomic operations per `get` are not free, and under many readers the same cache line is shared by all of them.
**Do:** re-run the JMH `get` benchmark at 1, 2, 4, 8, N threads. Run the mixed benchmark too. Compare against the Step 0.4 baseline.
**Done when:** you have a table with the delta. *(hypothesis)* Throughput per thread drops slightly and flattens at high thread counts because all readers CAS the same counter. Check with `perf stat` (cache misses) or a JFR CPU profile showing time in `AtomicInteger.incrementAndGet`.

### Step 1.4: Try the alternative and compare
**Learn:** there is always another design. Compare on data, not taste.
**Do:** implement a second variant in a branch, using a `StampedLock` optimistic read (or a `LongAdder`-style striped counter for the reference count). Run the same JMH benchmarks.
**Done when:** a short note in the perf log states which variant wins at which thread count, and which you keep. Keep one. Delete the other.

---

## Part 2: Write path (locks, group commit, single writer)

Goal: stop paying one fsync per write while holding the global lock.

### Step 2.1: Measure what the lock really costs
**Learn:** distinguish lock contention from fsync time.
**Do:** with W1 at 1, 8, 32, 128 connections, record JFR and compare the time in `jdk.JavaMonitorEnter` (waiting for the lock) with `jdk.FileForce` (fsync). Repeat on tmpfs, where fsync is nearly free.
**Done when:** you can say whether the cap is "one fsync at a time" (serialization, disk bound) or "lock handoff" (contention). *(hypothesis)* On a real disk it is serialization. On tmpfs it is contention on `writeLock`.

### Step 2.2: Replace `synchronized` with `ReentrantLock`
**Learn:** `ReentrantLock` supports `tryLock`, timeouts, interruptible waits, and fairness, and it never pins a virtual thread.
**Do:** replace `synchronized (writeLock)` with a `ReentrantLock`. Use `try { ... } finally { unlock(); }`. Leave the logic unchanged.
**Done when:** stress test passes. W1 and the JMH `put` benchmark are within noise of baseline, or you have a note saying why they are not. Check `jdk.VirtualThreadPinned` events before and after.

### Step 2.3: Separate "appended" from "durable"
**Learn:** a write is acknowledged only after it is durable, but the **fsync does not have to happen inside the lock**.
**Do:** introduce a small `SyncPolicy` (`EVERY_WRITE`, `GROUP`, `NONE`) so you can compare. Keep `EVERY_WRITE` as the default for now. Document what each one promises after a crash.
**Done when:** the policy is selectable (constructor argument or system property) and tests still pass with all three. `NONE` is only for benchmarking the ceiling.

### Step 2.4: Group commit
**Learn:** many writers can share one fsync. This is the same technique as Postgres WAL group commit and Kafka log flushing.
**Do:** under `GROUP`:
1. Writer takes the lock, appends, updates `keyDir`, records the append position (a sequence number), releases the lock.
2. Writer waits on a `CompletableFuture` (or a `Phaser` / `CountDownLatch` for its batch) that completes when a flush covering its sequence number finishes.
3. A single flusher thread (a virtual thread is fine) loops: wait for pending writers, call `force()` once, complete every future up to the synced sequence number.

Be careful with: the flusher failing (fail every waiting writer with the `IOException`), rolling to a new segment while a batch is pending (sync the old segment first), and `close()` (drain, then stop the flusher).
**Done when:** the stress test passes with `GROUP`. A crash test passes: kill -9 the process mid-write, restart, and confirm every **acknowledged** write is present.

### Step 2.5: Measure group commit
**Do:** run W1 at 1, 8, 32, 128 connections for `EVERY_WRITE` and `GROUP`. Count fsyncs with `strace -f -c -e trace=fdatasync -p <pid>`. Record ops/s, p50, p99, and fsyncs per second.
**Done when:** you can show that fsyncs per second stay roughly constant while ops/s grows with connections, and you have explained why p50 at 1 connection did not improve (or got slightly worse).
*(hypothesis)* At 1 connection group commit is no faster. At 32+ connections it is many times faster on a real disk.

### Step 2.6: Tune the batch
**Learn:** batching has a latency/throughput knob.
**Do:** try (a) flush immediately when a writer arrives and the flusher is idle, (b) wait up to X microseconds to collect more writers. Compare p50/p99/throughput.
**Done when:** you keep one policy and record why. Usually (a) is the better default because batching emerges naturally while the previous fsync is running.

### Step 2.7: Alternative: a single-writer thread
**Learn:** the actor / mailbox pattern. All mutation happens on one thread, which removes the need for the write lock.
**Do:** in a branch, replace the lock with a bounded `BlockingQueue<WriteCommand>` drained by one writer thread. Callers submit a command and wait on a future. The writer drains up to K commands, appends them, does one fsync, and completes the futures. Compaction phases 1 and 3 become commands on the same queue.
**Done when:** the stress test passes. Compare against Step 2.4 using JMH and W1. Record which has better p99 and which is simpler to reason about. Keep one.

### Step 2.8: Profile the new write path
**Do:** JFR during W1 at 32 connections. Look at `jdk.ThreadPark` (writers waiting for their future), `jdk.FileForce` (flusher), and allocation (futures and command objects). Produce a flame graph for CPU.
**Done when:** you can name the new top bottleneck. *(hypothesis)* The fsync itself, then `RecordCodec.encode` allocation, then future allocation.

---

## Part 3: Compaction

Goal: make compaction cheap for foreground traffic and remove the lock from the commit step where possible.

### Step 3.1: Measure foreground impact
**Learn:** compaction competes for the disk and the write lock.
**Do:** run W4 (hot keys, lots of dead records) at 32 connections while calling `compact()` every 10 seconds. Record p99 and p99.9 over time (per-second buckets), and mark when compaction runs.
**Done when:** you have a plot or table showing latency spikes (or their absence) during compaction phases 1 and 3.

### Step 3.2: Atomic keydir repoint with `replace`
**Learn:** `ConcurrentHashMap.replace(key, expected, new)` is a CAS. A concurrent `put` that already replaced the entry wins, and compaction's stale relocation is skipped.
**Do:** read `install`. If it repoints with `put`, change it to `keyDir.replace(key, from, to)`. Make sure a relocation skipped this way does not leave the old segment referenced (live data count stays correct).
**Done when:** a new test writes the same key while compaction runs and asserts the newest value always wins. The stress test passes.

### Step 3.3: Shrink the critical section in phase 3
**Learn:** hold a lock for the smallest possible work.
**Do:** measure how long phase 3 holds `writeLock` (log with `System.nanoTime()` or a JFR custom event). Move anything that does not need the lock out of it (for example, retiring input segments after the lock is released, using the reference counts from Part 1).
**Done when:** the lock hold time in phase 3 drops, and the stress test passes.

### Step 3.4: Background compaction scheduler
**Learn:** `ScheduledExecutorService` or a virtual-thread loop, `tryLock` for overlap protection, and clean shutdown.
**Do:** add a scheduler that triggers compaction when dead bytes / total bytes passes a threshold (track dead bytes with a `LongAdder`, which scales better than `AtomicLong` under contention). Use `compactionLock.tryLock()` so overlapping triggers are skipped. On `close()`, set `closing`, interrupt, and wait with a timeout.
**Done when:** under W4 the data directory size stays bounded without manual calls, and `close()` while a compaction runs never hangs or corrupts data (test it).

### Step 3.5: Measure the trade-off
**Do:** run W4 for 10 minutes with thresholds of 30%, 50%, 70%. Record throughput, p99, disk usage, and total bytes written (write amplification).
**Done when:** you can state which threshold you would choose and why.

---

## Part 4: Network and load control

### Step 4.1: Measure replication latency
**Learn:** sequential replication makes latency the **sum** of peer latencies.
**Do:** run W5 (3 nodes) and record PUT latency. Add an artificial delay to one peer (for example, `tc qdisc ... netem delay 50ms` on loopback, or a sleep in a test handler).
**Done when:** you can show PUT latency grows with the slowest peer, added together across peers.

### Step 4.2: Parallel replication
**Learn:** fan-out with `CompletableFuture` and `sendAsync`, or with structured concurrency.
**Do:** replace the sequential loop in `KvHandler.replicate` with parallel sends. Add a timeout per peer (`orTimeout`). Keep the current behavior of logging, not failing, when a peer is down.
**Done when:** a test with two fake peers (one slow) shows the request time follows the slowest peer, not the sum. Re-run W5.

### Step 4.3: Structured concurrency and quorum
**Learn:** `StructuredTaskScope` (preview in Java 25, so you need `--enable-preview` in the compiler and run configuration) ties subtasks to a scope, cancels the leftovers, and propagates errors.
**Do:** fork one subtask per peer. Write a custom joiner that returns as soon as a majority of peers acknowledge, and cancels the rest. Leave it behind a flag, since this changes the consistency story (see the Raft roadmap).
**Done when:** a test shows the request returns after a majority, a failing peer does not hang the request, and cancelled sends do not leak threads (check with `jcmd <pid> Thread.print`).

### Step 4.4: Backpressure
**Learn:** unlimited virtual threads mean unlimited queueing. An overloaded server should say no quickly.
**Do:** add a `Semaphore` (or a bounded queue) that limits in-flight writes. Use `tryAcquire` with a short timeout and return HTTP 503 when it fails. Make the limit configurable.
**Done when:** with W1 at 1000 connections, p99 stays bounded and excess requests get fast 503 responses, instead of latency growing without limit. Compare with the baseline at 1000 connections. Use an **open-loop** generator for this test (see coordinated omission in the benchmarking roadmap), otherwise the client hides the queueing.

### Step 4.5: Check for pinning and thread leaks
**Do:** run W1, W2, W3 with `-Djdk.tracePinnedThreads=full`, and record JFR `jdk.VirtualThreadPinned`. Take a thread dump after a load test and confirm no stuck threads remain.
**Done when:** there are no pinning events longer than a few milliseconds, or each one is explained.

---

## Part 5: Wrap up

### Step 5.1: jcstress for the trickiest piece
**Learn:** `jcstress` runs tiny concurrent programs millions of times and reports every outcome it sees, including illegal ones.
**Do:** write a jcstress test for the segment reference count (Step 1.1): one actor retires, another acquires and releases. Assert that the segment is never used after close and is closed exactly once.
**Done when:** jcstress reports no forbidden outcomes. Then break the CAS loop on purpose and confirm it reports one.

### Step 5.2: Final comparison
**Do:** re-run the full Step 0.3 matrix and the Step 0.4 JMH suite on the final code. Compare against the baseline.
**Done when:** the [results table](#results-table) is complete.

### Step 5.3: Write it up
**Do:** for each step, write 3 to 5 lines in `docs/perf-log.md`: hypothesis, result, what the profile showed, kept or reverted.
**Done when:** someone else could repeat your measurements from the notes.

---

## Results table

Fill this in as you go. Throughput is ops/s at the stated connection count. Use the median of three runs.

| Step | Change | Workload | Conns | Before | After | p99 before | p99 after | Kept? |
| :--- | :--- | :--- | ---: | ---: | ---: | ---: | ---: | :--- |
| 1.1 | Ref-counted segments | W3 | 32 | | | | | |
| 2.2 | `ReentrantLock` | W1 | 32 | | | | | |
| 2.4 | Group commit | W1 | 32 | | | | | |
| 2.7 | Single-writer thread | W1 | 32 | | | | | |
| 3.2 | CAS keydir repoint | W4 | 32 | | | | | |
| 3.4 | Background compaction | W4 | 32 | | | | | |
| 4.2 | Parallel replication | W5 | 32 | | | | | |
| 4.4 | Backpressure | W1 | 1000 | | | | | |

## Pitfalls

- **Measuring on a laptop on battery or with other loads running.** Results drift by 2x.
- **Benchmarking with fsync on tmpfs and drawing conclusions about disks.** Test both and say which.
- **Closed-loop clients hiding queueing.** Use an open-loop generator when you test overload.
- **Believing a passing stress test.** It only samples interleavings. Add `jcstress` for the small, tricky pieces.
- **Averaging latencies.** Use percentiles. Report p99 and p99.9.
- **Group commit that acknowledges before the fsync completes.** That is `NONE` with a nicer name. Verify with the kill -9 test.
- **Holding a lock while completing a future.** Completion callbacks may run user code. Complete futures after releasing the lock.
- **Forgetting the failure path.** A flusher that dies silently leaves every writer waiting forever. Always complete futures exceptionally on error and always use timeouts in tests.
- **Optimizing the wrong thing.** Profile first. The measured bottleneck is often not the one you expected.
- **Several changes in one measurement.** You will not know which one helped.

## Tools to install (as you reach them)

| Tool | Used in | Purpose |
| :--- | :--- | :--- |
| JDK Mission Control | 0.5, 2.1, 2.8 | Read JFR files, lock and park events. |
| JMH | 0.4 onward | Microbenchmarks with threads. |
| `jcmd`, `jstack` | 4.3, 4.5 | Thread dumps, JFR control. |
| async-profiler | 2.8 | CPU and lock flame graphs. |
| `strace` | 2.5 | Count fsync calls. |
| `perf` | 1.3 | Cache misses on shared counters. |
| `tc` (netem) | 4.1 | Add network delay. |
| A load generator with open-loop mode (for example `wrk2`, `vegeta`, `k6`) | 4.4 | Overload tests without coordinated omission. |
| jcstress | 5.1 | Memory-model stress tests. |

## References

- *Java Concurrency in Practice*, Goetz et al. (chapters on the memory model, lock design, and building blocks).
- *The Art of Multiprocessor Programming*, Herlihy and Shavit (locks, CAS, memory reclamation).
- JEP 444 (virtual threads) and the structured concurrency JEPs for the current preview status.
- OpenJDK `jcstress` and JMH sample projects.
- Bitcask paper (Sheehy and Smith) for the original design this store follows.
