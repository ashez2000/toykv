# Concurrency, Benchmarking and Profiling Roadmap

A learning path for ToyKV that assumes you have never benchmarked or profiled before. It teaches the tools first, then uses them to find and fix real bottlenecks. Every change is measured before and after.

Do the tasks in order. Each one builds on the previous one. Every task has four parts:

- **What**: the thing you build or run.
- **Why**: what you learn from it.
- **How**: concrete steps, commands or hints.
- **Done when**: a check you can verify yourself.

---

## Part A: Concepts you need first

Read this once before Phase 0. Come back to it when a word is unfamiliar.

### Benchmarking vs profiling

| | Question it answers | Example |
|---|---|---|
| **Benchmark** | "How fast is it?" | `put` does 800 ops/s. |
| **Profile** | "Where does the time go?" | 95% of the time in `put` is spent in `fsync`. |

You benchmark to get a number, and you profile to explain the number. You need both. A benchmark without a profile tells you something is slow but not why. A profile without a benchmark cannot tell you whether your fix helped.

### The numbers you will see

- **Throughput**: operations completed per second (ops/s). Higher is better.
- **Latency**: how long one operation takes (ms or µs). Lower is better.
- **Percentiles (p50, p99)**: sort all latencies. p50 (the median) is the value half the requests beat. p99 is the value 99% of requests beat, so 1 in 100 is slower. Users feel the slow tail, so p99 matters more than the average. An average hides slow outliers.
- **Variance / noise**: running the same test twice gives different numbers. If run A gives 1000 ops/s and run B gives 1050, the 5% gap may be noise. You must measure the noise (Task 0.3) before you can trust any improvement.
- **Throughput and latency are linked but not the same.** Batching work usually raises throughput and also raises the latency of each single operation. Phase 3 shows this directly.

### Why Java benchmarks are tricky

- **JIT warmup**: the JVM starts by interpreting code, then compiles hot code to fast machine code. The first seconds are slower. A benchmark that includes them measures the wrong thing.
- **Dead-code elimination**: if you never use a result, the JIT may delete the code you meant to time. JMH (the benchmark framework) prevents this when you return the value or give it to a `Blackhole`.
- **Garbage collection (GC)**: pauses and allocation cost add noise.
- **Other programs on your machine**: a browser tab can change results.

This is why you use **JMH** (Java Microbenchmark Harness) instead of `System.nanoTime()` around a loop. JMH handles warmup, forks fresh JVMs, and guards against dead-code elimination.

### Concurrency words

- **Thread**: a unit of execution. **Virtual thread**: a cheap thread managed by the JVM. ToyKV's HTTP server uses one per request.
- **Lock / monitor**: only one thread may hold it. `synchronized` takes a monitor. Others wait.
- **Contention**: many threads want the same lock. They queue, and throughput stops growing as you add threads.
- **fsync**: asks the operating system to push buffered data to the physical disk. It is slow (often 0.1 to 10 ms) compared with a memory write (nanoseconds). It is what makes a write durable.
- **Durability**: a write survives a crash or power loss once it has been fsynced.
- **Race condition**: the result depends on timing between threads. It may pass 999 runs and fail the 1000th.
- **Linearizability**: a concurrent store behaves as if each operation happened at one instant between its start and end.

### The tools

| Tool | Use it to | Ships with JDK? |
|---|---|---|
| **JMH** | Benchmark one method precisely. | No. Add as a Maven dependency. |
| **LoadGen** (you write it) | Benchmark the whole HTTP server under many clients. | No. |
| **JFR** (Java Flight Recorder) | Record what the JVM did: hot methods, lock waits, GC, allocation, file I/O. Low overhead. | Yes. |
| **JDK Mission Control (JMC)** | A GUI to open `.jfr` files. | Separate download. |
| **`jfr`** command | Print or summarize `.jfr` files in the terminal. | Yes. |
| **`jcmd`** | Talk to a running JVM: start JFR, take thread dumps. | Yes. |
| **`jstack`** | Print thread stacks (older way to do a thread dump). | Yes. |
| **jcstress** | Stress-test tiny concurrent code to expose races. | No. Separate project. |
| **async-profiler** (optional) | A sampling CPU profiler with flame graphs. | No. |

### The method (the loop you will repeat)

1. **Measure** a baseline.
2. **Profile** to find the biggest cost.
3. **Change one thing.**
4. **Measure again** with the same setup.
5. **Keep** the change only if the gain is larger than the noise. Write the result down either way.

---

## Part B: What the code does today

| Area | Current behaviour | Why it matters |
|---|---|---|
| `Bitcask.put` / `delete` | One `synchronized (writeLock)` block. Inside it: encode, append, update keydir, then `active.sync()` (an fsync) on every write. | All writers are serialized, and each one waits for a disk flush. Throughput is bounded by fsync latency. |
| `Bitcask.get` | Lock-free. Reads `keyDir` (`ConcurrentHashMap`), then a positional `FileChannel` read. Retries if a compaction closed the segment. | Good baseline for read scaling. The retry loop is a concurrency subtlety worth testing. |
| `Bitcask.compact` | `compactionLock` (`ReentrantLock`) allows one compaction at a time. It takes `writeLock` at the start and at commit. The copy runs outside `writeLock`. | Compaction pauses writers briefly. The pause length is unmeasured. |
| `Bitcask.close` | `closing` is volatile, `closed` is guarded by `writeLock`. | A hand-rolled shutdown protocol. |
| `App` | `HttpServer` with `newVirtualThreadPerTaskExecutor()`. | Requests are cheap to start. Blocking inside `synchronized` or on I/O is the main cost. |
| `KvHandler.replicate` | A `HttpClient` loop over `peers` for each write. Verify whether it waits for each peer in turn. | Possible sequential network calls on the write path. |
| Logging | `log.debug(...)` on every put and get. | Cheap when disabled, but worth proving with a benchmark. |
| Tests | `BitcaskTest`, `RecordCodecTest`, `AppTest`. No concurrent tests. | Concurrency bugs need dedicated tests. |

**Hypothesis to test (do not assume it):** writes are slow because every `put` waits for an fsync while holding one global lock. Phase 1 confirms or rejects this with evidence.

Tooling: the JDK (Java 25) provides JFR, `jcmd`, `jstack` and `jfr`. JMH and jcstress are **not** in `pom.xml` yet. You add them in Phase 0 and Phase 2. async-profiler is optional.

---

## Phase 0: Measure first

Goal: get a repeatable baseline. **Do not change `Bitcask` in this phase.** If you change the code now, you have nothing to compare against later.

### 0.1 Add a `bench` Maven profile
- **What**: add JMH (`org.openjdk.jmh:jmh-core` and `jmh-generator-annprocess`) in a separate Maven profile, so the normal shaded jar stays small.
- **Why**: benchmark code and dependencies should not ship with the server. A profile keeps `mvn package` unchanged.
- **How**:
  1. Put benchmarks under `src/bench/java` (add it with `build-helper-maven-plugin`) or `src/test/java/.../bench`. Pick one and note why.
  2. In the profile, configure the annotation processor and the `maven-shade-plugin` with the `org.openjdk.jmh.Main` main class and the final name `benchmarks`.
  3. Copy the setup from the JMH archetype (`mvn archetype:generate -DarchetypeGroupId=org.openjdk.jmh -DarchetypeArtifactId=jmh-java-benchmark-archetype`) in a scratch folder. It shows a working `pom.xml`.
- **Done when**: `mvn -Pbench package` produces `target/benchmarks.jar`, and `java -jar target/benchmarks.jar -l` lists your benchmarks. `mvn package` without the profile is unchanged.

### 0.2 Write the first JMH benchmarks for `Bitcask`
- **What**: benchmarks for `put` (64 B and 4 KB values), `get` (hit), `get` (miss), and `delete`.
- **Why**: this is your first baseline, and you learn the JMH vocabulary.
- **How**:
  - Annotations to learn: `@State(Scope.Benchmark)`, `@Setup(Level.Trial)` / `@TearDown(Level.Trial)`, `@Benchmark`, `@BenchmarkMode`, `@OutputTimeUnit`, `@Param`, `@Warmup`, `@Measurement`, `@Fork`.
  - Create a temp directory in `@Setup`, open a `Bitcask` there, and delete it in `@TearDown`.
  - Pre-load keys in `@Setup` for the `get` benchmarks. A `get (hit)` on an empty store measures nothing useful.
  - Use `Mode.Throughput` for ops/s and `Mode.SampleTime` for percentiles (p50, p99). Run both.
  - Return the value from `get`, or pass it to a `Blackhole`, so the JIT cannot remove the call.
  - For `put`, vary the key (a counter) or the file grows with identical overwrites. Decide which you are measuring and write it down.
  - Run with one thread first: `java -jar target/benchmarks.jar BitcaskBench -t 1`.
  - Expect `put` to be slow (fsync on every write). A low number here is the starting point, not a mistake.
- **Done when**: you have a table in `docs/bench-results.md` with ops/s and p50 / p99 for each benchmark.

### 0.3 Learn to read the numbers (measure the noise)
- **What**: run each benchmark several times with different settings and record how much results vary.
- **Why**: this is the most important skill in this roadmap. A change smaller than the noise is not a real improvement.
- **How**:
  - `-f` is the number of forks (fresh JVMs). `-wi` is warmup iterations. `-i` is measurement iterations. Try `-f 1 -wi 2 -i 3`, then `-f 3 -wi 5 -i 5`.
  - Run the same command 5 times on different occasions and compute the spread: `(max - min) / mean`.
  - Read the JMH `Score` and `Error` columns. The error is a 99.9% confidence interval. If two scores' intervals overlap, you cannot say they differ.
  - Add `-prof gc` and look at `gc.alloc.rate.norm` (bytes allocated per operation) and `gc.count`.
- **Done when**: you can write "benchmark X varies by about ±N% between runs" for each benchmark, and you have picked the fork and warmup settings you will use from now on.

### 0.4 Add an HTTP load generator
- **What**: a small `LoadGen` class that drives the whole server over HTTP.
- **Why**: JMH measures one method. `LoadGen` measures the real system, including HTTP, threads and replication.
- **How**:
  - Use `java.net.http.HttpClient` and virtual threads. Options: number of clients, duration, read/write ratio, key distribution, value size.
  - Key distributions: **uniform** (every key equally likely) and **Zipf-like** (a few keys get most of the traffic, which is common in real systems).
  - Record every request's latency in a list or an `HdrHistogram`-style bucket array. Print throughput, p50, p95, p99 and max. Do not print only averages.
  - Do a **warmup** period first and discard it.
  - Beware **coordinated omission**: if the server stalls, closed-loop clients (send, wait, send) stop sending and under-record the slow period. For now, note the limitation in the file header. You can fix it later by sending at a fixed rate and measuring from the intended send time.
  - Run the load generator on the same machine only if you note it. It competes for CPU with the server.
- **Done when**: running it against one node prints throughput and percentiles, and two runs agree within a few percent.

### 0.5 Record the hardware and settings
- **What**: a header in `docs/bench-results.md`.
- **Why**: numbers without context cannot be compared, including by you in three months.
- **How**: record CPU model (`lscpu`), core count, RAM, disk type (`lsblk -d -o NAME,ROTA,MODEL`; `ROTA=0` is an SSD), filesystem, OS, `java -version`, JVM flags, git commit, and the fsync setting. Add a result table template with columns: date, commit, benchmark, threads, score, error, notes.
- **Done when**: someone else could reproduce your run from the file alone.

**Exit check:** you can rerun the baseline on another day and get results within your measured variance.

---

## Phase 1: Profile the baseline

Goal: find the real bottleneck before fixing anything. Profiling replaces guessing.

### 1.1 Record a JFR profile under load
- **What**: record the server while `LoadGen` runs a write-heavy mix (for example 90% writes).
- **Why**: JFR samples where the program spends CPU time. You see which methods are hot.
- **How**:
  - Start the server: `java -XX:StartFlightRecording=filename=base.jfr,settings=profile -jar target/toykv-*.jar ...` (use your real jar name and arguments from `start.sh`).
  - Run `LoadGen` for 60 seconds. Stop the server cleanly so the file is written. Or start a recording on a live process: `jcmd <pid> JFR.start name=r settings=profile filename=base.jfr duration=60s`.
  - Look at it: `jfr summary base.jfr` (which events exist), `jfr view hot-methods base.jfr` (top methods), `jfr print --events jdk.ExecutionSample base.jfr` (raw samples). Or open it in JDK Mission Control and use the Method Profiling view.
  - Note: `jdk.ExecutionSample` samples threads that are **running Java code**. A thread blocked in fsync or waiting on a lock does not show up there. That is why you need the next tasks too.
- **Done when**: you have a list of the top 5 hot methods with sample counts, and you can say what each one does.

### 1.2 Find the lock contention
- **What**: look for threads waiting on `writeLock`.
- **Why**: if all writers queue on one lock, adding threads will not add throughput.
- **How**: with `settings=profile`, JFR records `jdk.JavaMonitorEnter` (waiting to enter a `synchronized` block) when the wait exceeds a threshold (20 ms by default in `profile`). Lower it if you see nothing, for example by copying `profile.jfc` and editing the threshold. Use `jfr print --events jdk.JavaMonitorEnter base.jfr` and look at the monitor class and the stack trace. In JMC, use the Lock Instances page.
- **Done when**: you can say "`writeLock` was the most contended monitor, and threads waited X ms in total (or Y ms on average)". If you find something else, write that down. It is a valid result.

### 1.3 Measure the fsync cost
- **What**: find how much time a write spends in `fsync` compared with everything else.
- **Why**: this tests the main hypothesis from Part B.
- **How**:
  - Option 1: use the `jdk.FileForce` JFR event (it records `FileChannel.force` calls). Enable it with a threshold of 0 ms if needed.
  - Option 2: temporarily wrap `active.sync()` with `System.nanoTime()` and accumulate in a `LongAdder`. Print the totals at shutdown. **Do not commit this code.** Use a throwaway branch.
  - Compare: time in `force` vs time encoding and appending.
- **Done when**: you have a number like "fsync is N% of the time inside `put`" and an average fsync latency for your disk.

### 1.4 Take thread dumps
- **What**: take a snapshot of every thread while the server is loaded.
- **Why**: a dump shows what each thread is doing right now. Many threads stuck at the same line points to a bottleneck.
- **How**: `jcmd <pid> Thread.dump_to_file -format=json dump.json`. This format includes virtual threads, while plain `jstack` shows only platform threads. Search the file for `writeLock` or `Bitcask.put`, and count how many threads wait at that line. Take 3 dumps a few seconds apart.
- **Done when**: you can say how many virtual threads were blocked on the write path in each dump.

### 1.5 Profile allocation and GC
- **What**: find how much garbage a `put` and a `get` create.
- **Why**: allocation costs CPU and triggers GC pauses. Reducing it is often a cheap win, but only if it matters.
- **How**:
  - JMH: `-prof gc` shows bytes allocated per operation (`gc.alloc.rate.norm`).
  - JFR: look at `jdk.ObjectAllocationSample` and `jdk.GarbageCollection`. Use `jfr view allocation-by-site base.jfr`.
  - Run the server with `-Xlog:gc` to see GC pauses in the console.
  - Check `RecordCodec.encode` and `Segment.read` in particular.
- **Done when**: you have bytes per operation for `put` and `get`, and the GC pause time as a share of total time.

### 1.6 Write a one-page findings note
- **What**: `docs/findings-baseline.md`.
- **Why**: it forces you to turn data into a decision, and it sets the order of Phases 3 and 4.
- **How**: a ranked list. For each bottleneck: what it is, the evidence (numbers, file names), and the likely fix. Include things that were **not** a problem.
- **Done when**: every claim in the note has a number behind it.

**Exit check:** you can state, with numbers, what limits write throughput and what limits read throughput.

---

## Phase 2: Concurrency correctness tools

Goal: be able to detect bugs before adding more concurrency. Faster code that loses data is worse than slow code. These tests protect every later phase.

### 2.1 Write a stress test for the existing code
- **What**: many threads hammer the store while compaction runs.
- **Why**: concurrency bugs only appear under real contention. Single-threaded tests cannot find them.
- **How**:
  - Start N threads (for example 8). Give each thread its **own key range** (`t3-key-0` to `t3-key-99`). Disjoint ranges make the expected final state exact: each key must hold the last value its owner wrote.
  - Each thread does random `put`, `get`, `delete`, and keeps a local `HashMap` as the model. After each `get`, compare with the model.
  - A separate thread calls `compact()` in a loop until the workers finish.
  - After the run: compare every key with the models. Then close, reopen the store, and compare again (this tests recovery).
  - Use a fixed random seed that you print on failure, so you can replay.
  - Use `ExecutorService` + `CountDownLatch` (or `CyclicBarrier`) so all threads start together.
  - Collect exceptions from worker threads. A failure inside a thread that nobody checks is a silent pass.
- **Done when**: the test passes on the current code, and runs in under about 30 seconds.

### 2.2 Test the `get` retry path
- **What**: force a read to hit a segment that compaction just closed.
- **Why**: this path almost never runs by luck, so it is the kind of code that stays broken for years.
- **How**: add a small test-only hook (a package-private `Runnable` field, or a `CountDownLatch`) between "read keydir" and "read segment" in `get`. In the test: start a `get`, pause it at the hook, run `compact()`, release it. Do two cases: the key still exists (it moved to the new segment) and the key was deleted before compaction.
- **Done when**: both cases pass, and breaking the retry (comment it out) makes the first one fail.

### 2.3 Test close during activity
- **What**: call `close()` while writers and compaction are running.
- **Why**: shutdown is a classic source of hangs and half-written files.
- **How**: start writers and a compaction loop, call `close()` after a short delay, then check that every thread ends within a timeout (use `assertTimeoutPreemptively` or `Future.get(timeout)`). Writers that run after close must throw a clear exception (not a `NullPointerException` or a hang). Reopen and verify that every write that **returned successfully** is present.
- **Done when**: 50 repeated runs show no hang and no lost acknowledged write.

### 2.4 Add jcstress for one small piece
- **What**: a jcstress test for the `closing` / `closed` handshake or a keydir update.
- **Why**: jcstress runs a tiny scenario millions of times across thread interleavings and reports the outcomes it saw. It shows how a race looks, which is hard to learn from reading.
- **How**:
  1. Read the jcstress samples (link below). Start with `JCStress_APISample_01_Simple`.
  2. jcstress is normally its own Maven module (it has an archetype). Create it in a separate folder or module so it does not touch the server jar.
  3. Write a small **model** of the code (a class with two fields and two methods) instead of using `Bitcask` directly.
  4. Write one correct version and one with a deliberate bug (for example, a plain field instead of `volatile`). Confirm that the buggy one reports a forbidden outcome.
- **Done when**: you can explain what each outcome in the report means, and the buggy version fails.

### 2.5 Repeat the tests under different conditions
- **What**: run the stress tests many times and with different JVM settings.
- **Why**: a race may show in 1 of 1000 runs. Repetition and different timing raise the chance.
- **How**: use JUnit's `@RepeatedTest(100)`. Try `-XX:+UseSerialGC`, `-XX:+UseParallelGC` and the default G1, and different CPU counts (`-XX:ActiveProcessorCount=2`, `=16`). Java has no built-in thread sanitizer, so repetition and variation are your substitute. Record any failure with its seed.
- **Done when**: you have a table of settings and pass rates, and know whether the test is flaky.

### 2.6 Write a linearizability checker (stretch)
- **What**: record every operation's start and end time, then check that some sequential order explains the results.
- **Why**: it is the formal definition of "the store behaves correctly under concurrency".
- **How**: start with one key and put / get only. Record `(start, end, op, value)`. Try all orderings that respect "if A ended before B started, A comes first" and check each against a plain `HashMap`. Keep histories short (10 to 20 operations), because the search grows quickly.
- **Done when**: it accepts a history from the real store and rejects a hand-made impossible one (a `get` that returns a value never written).

**Exit check:** a deliberately introduced race (for example, remove the `writeLock` in `delete`) makes at least one test fail reliably. Undo the change afterward. A test that never fails is not proven to work.

---

## Phase 3: Fix the write path

Goal: raise write throughput while keeping durability. Each task has a benchmark before and after. Follow the method loop from Part A, and run the Phase 2 tests after every change.

### 3.1 Make durability a setting
- **What**: a `SyncPolicy` enum: `ALWAYS` (today), `INTERVAL` (a background thread fsyncs every N ms), `NEVER`.
- **Why**: it makes the cost of durability visible. It also shows that "faster" often means "less safe".
- **How**: add the enum and a constructor parameter. Keep `ALWAYS` as the default so behaviour does not change. For `INTERVAL`, a background thread calls `sync()` on a timer. Benchmark all three with the same JMH benchmark. Write a table: policy, ops/s, and **what a crash can lose** (`ALWAYS`: nothing acknowledged. `INTERVAL`: up to N ms of writes. `NEVER`: whatever the OS had not flushed).
- **Done when**: you have the table, and `ALWAYS` results match your Phase 0 baseline within the noise.

### 3.2 Move encoding outside the lock
- **What**: check that all work that does not need the lock happens before taking it.
- **Why**: time inside a lock is time every other writer waits.
- **How**: `put` already encodes before locking. Check `delete`, and check `String.getBytes` calls. Benchmark before and after. With fsync dominating, expect little change. **A negative result is a valid result.** Write it down.
- **Done when**: you have a before/after number and a conclusion, even if it is "no change".

### 3.3 Group commit
- **What**: writers put their record on a queue. One writer thread takes everything waiting, appends it all, does **one** fsync, then completes each caller's `CompletableFuture`.
- **Why**: fsync cost is mostly fixed per call, not per byte. One fsync for 32 writes costs about the same as one fsync for 1 write, so throughput can rise by a large factor without losing durability.
- **How**:
  - Keep `ALWAYS` semantics: `put` returns only after its data is flushed. Inside `put`, create the future, enqueue, and `future.get()` (cheap on a virtual thread).
  - The writer loop: block for the first item, drain more with `drainTo`, append all, `sync()` once, update the keydir, complete the futures.
  - Update the keydir only after the data is appended, so a reader never sees a location that is not written.
  - Benchmark with 1, 4, 16 and 64 threads (`-t`). With 1 thread you will see **no gain** or a small loss. The gain appears with more threads.
- **Done when**: throughput grows with thread count, and the Phase 2 tests pass.

### 3.4 Tune the batching
- **What**: add a maximum batch size and a maximum wait.
- **Why**: waiting longer builds bigger batches (more throughput) but adds latency to each write. You choose the trade-off.
- **How**: use `@Param` in JMH for batch size (for example 1, 8, 64, 512) and wait (0, 100 µs, 1 ms). Record throughput and p99 latency for each. Plot the two against each other.
- **Done when**: you can say which setting you would choose and why.

### 3.5 Choose the handoff structure
- **What**: compare `ArrayBlockingQueue`, `LinkedTransferQueue`, and a hand-written lock-and-condition queue.
- **Why**: the queue sits on every write. Different designs have different contention costs.
- **How**: put each behind a small interface, run the same benchmark, and compare. Pick one and write why. Note that a bounded queue also gives you backpressure for free (a full queue blocks producers).
- **Done when**: the choice is backed by numbers that differ by more than the noise. If they do not, pick the simplest.

### 3.6 Handle failures in a batch
- **What**: if the fsync throws, every waiting caller gets the exception, and the store refuses further writes.
- **Why**: after a failed fsync, you do not know what is on disk. Continuing could silently lose data. (This is a real, well-known database pitfall.)
- **How**: make `Segment` an interface or add a test-only subclass that throws on `sync()` after N calls. Test that: all futures in the batch fail, later `put`s fail with a clear error, and `get` still works.
- **Done when**: the test passes, and no caller can hang forever.

### 3.7 Replace `synchronized` with an explicit lock and compare
- **What**: swap `writeLock` for a `ReentrantLock`, once unfair (default) and once fair.
- **Why**: it teaches the difference between lock types, and whether virtual threads care.
- **How**: benchmark all three. Since Java 24, `synchronized` no longer pins virtual threads to their carrier thread (JEP 491), so expect a small difference. Confirm with JFR that nothing pins: look for `jdk.VirtualThreadPinned` events. Fair locks usually have lower throughput but less starvation. Check p99 as well.
- **Done when**: you have a table and a decision, and no pinned events appear.

**Exit check:** write throughput with `ALWAYS` at 64 threads is clearly above the Phase 0 baseline, with the same durability guarantee.

---

## Phase 4: Scale the read path

Goal: reads should scale with core count. If 8 threads give 8 times the throughput of 1, reads scale perfectly. Reality will be lower.

### 4.1 Measure read scaling
- **What**: run the `get` benchmark with 1, 2, 4, 8 and N threads (N = your core count).
- **Why**: the shape of the curve tells you where a bottleneck begins.
- **How**: use `-t` in JMH. Plot ops/s against threads. Find where the line bends or flattens. Then run JFR at the flat part and look for the cause (a shared lock, a shared counter, memory bandwidth, or the disk).
- **Done when**: you have the chart and one sentence explaining its shape. Note that reads served from the OS page cache are fast, so the file may be fully cached. Say whether your data fits in RAM.

### 4.2 Look for false sharing and shared counters
- **What**: compare `AtomicLong` with `LongAdder` for a hit counter.
- **Why**: when many threads update one variable, its cache line bounces between CPU cores. `LongAdder` spreads updates across cells and sums them on read.
- **How**: add a temporary counter to `get`, benchmark with 1, 4 and 8+ threads for both types. Expect no difference at 1 thread and a clear gap at 8+.
- **Done when**: you can show the gap, and explain why it appears only with more threads.

### 4.3 Reduce allocation per read
- **What**: reuse buffers in `Segment.read` instead of allocating each time.
- **Why**: less garbage means less GC work. But it only matters if it is a visible cost.
- **How**: first check `-prof gc` for bytes per `get`. Try a `ThreadLocal<ByteBuffer>`. With virtual threads, a thread-local is per virtual thread, and there may be millions of them, so it may save nothing or waste memory. Alternatives: a small buffer pool. Compare each against the baseline.
- **Done when**: you have a result (better, same, or worse) with numbers.

### 4.4 Add a read cache
- **What**: a bounded in-memory cache in front of `Segment.read`.
- **Why**: skewed (Zipf) traffic hits the same keys again and again. A cache can serve them without I/O. It also teaches the hardest problem: keeping it correct.
- **How**:
  1. Start simple: `LinkedHashMap` (access order, `removeEldestEntry`) under one lock.
  2. Then a **striped** version: 16 or 64 independent caches chosen by `hash(key)`, each with its own lock.
  3. Benchmark both with Zipf-like keys, and with uniform keys (where a cache helps little).
  4. Invalidate on `put`, `delete` and compaction. A stale cached value is a correctness bug.
  5. Run the Phase 2 stress test with the cache on.
- **Done when**: the stress test passes with the cache, and you know the hit rate and speedup for each variant.

### 4.5 Shard the store (stretch)
- **What**: split the keyspace into S independent `Bitcask` instances by `hash(key) % S`.
- **Why**: each shard has its own write lock and files, so writers on different shards do not block each other.
- **How**: wrap S instances behind the `Store` interface. Benchmark writes with S = 1, 2, 4, 8. Write about what you lost: whole-store compaction, ordered scans (if you add them), and slower recovery.
- **Done when**: you have the scaling numbers and the list of trade-offs.

### 4.6 Try `StampedLock` or a read-write lock (optional)
- **What**: compare against the lock-free read design.
- **Why**: it shows when locks are worth their cost.
- **How**: only if a read path ends up needing a lock. Benchmark and write why lock-free won or lost.
- **Done when**: the note is written.

**Exit check:** you have a read-scaling chart and can explain its shape.

---

## Phase 5: Compaction and background work

Goal: make background tasks predictable. Background work competes with foreground requests.

### 5.1 Measure the compaction pause
- **What**: time how long `writeLock` is held at compaction start and commit.
- **Why**: this is how long writers are blocked by compaction. It is currently unmeasured.
- **How**: add timing around the two locked sections (a temporary or permanent metric). Run `LoadGen` writes while a loop calls `compact()`. Compare p99 write latency with and without compaction.
- **Done when**: you have the pause length and the p99 difference.

### 5.2 Add a background compaction scheduler
- **What**: trigger `compact()` automatically when dead bytes exceed a threshold.
- **Why**: today nothing triggers compaction, so disk use grows forever.
- **How**: track dead bytes (the size of overwritten or deleted records) with a `LongAdder` or a per-segment `AtomicLong`. A `ScheduledExecutorService` (or a virtual thread with a sleep loop) checks every few seconds. Keep a minimum interval so it does not run in a loop.
- **Done when**: a test writes the same keys repeatedly and sees disk size stop growing.

### 5.3 Throttle compaction I/O
- **What**: a rate limiter on the compaction copy.
- **Why**: an unthrottled merge can saturate the disk and slow foreground writes.
- **How**: a simple token bucket or a sleep after each N MB. Benchmark foreground p99 with throttling off and on at a few rates.
- **Done when**: you have a table of throttle rate, p99 write latency, and compaction duration. Slower compaction is the cost.

### 5.4 Make shutdown graceful
- **What**: `close()` signals the scheduler, waits for it with a timeout, and then closes segments.
- **Why**: closing files under a running compaction corrupts or crashes.
- **How**: use `shutdown()`, `awaitTermination(timeout)`, then `shutdownNow()` as a last resort. Re-run the Phase 2.3 test.
- **Done when**: the close test passes with the scheduler on.

### 5.5 Use structured concurrency (preview) for the lifecycle
- **What**: run the background workers in a `StructuredTaskScope` so they cannot outlive the store.
- **Why**: it ties the lifetime of tasks to a scope, which prevents leaks.
- **How**: it is a **preview** feature in JDK 25, so you need `--enable-preview` at compile and run time, and its API has changed between releases. Read the current JEP and Javadoc first. This task is optional if the API does not fit.
- **Done when**: workers stop when the scope closes, or you have written why you skipped it.

**Exit check:** p99 write latency during compaction stays within a stated bound.

---

## Phase 6: The HTTP and replication layer

Goal: remove blocking and serial work from the request path.

### 6.1 Profile the HTTP server
- **What**: compare full-server throughput with the direct `Bitcask` benchmark.
- **Why**: the gap is the cost of HTTP, parsing and logging.
- **How**: run `LoadGen` against a single node with no peers. Record JFR. Compare with the JMH number for the same operation. Try turning `debug` logging off and on (`logback.xml`) to measure its cost.
- **Done when**: you can say how much of the time is HTTP.

### 6.2 Compare executors
- **What**: virtual threads, a fixed pool of platform threads, and a pool sized to the core count.
- **Why**: it shows what virtual threads give you when work blocks.
- **How**: make the executor configurable (an environment variable). Run `LoadGen` at 10, 100, 1000 and 10000 concurrent clients for each. Watch throughput, p99 and memory.
- **Done when**: you have a table and can say where each option wins.

### 6.3 Parallelize replication
- **What**: if `replicate` waits for each peer in turn, send to all peers at once.
- **Why**: sequential calls add up. Parallel calls cost about the slowest peer.
- **How**: use `HttpClient.sendAsync` and `CompletableFuture.allOf`. Measure write latency with 2 peers before and after. A test peer that adds a delay (a sleep) makes the difference easy to see.
- **Done when**: latency with 2 peers is close to the slowest peer, not the sum.

### 6.4 Add timeouts and cancellation
- **What**: per-request timeouts on peer calls.
- **Why**: without them, one slow peer can hold every client request open.
- **How**: use `HttpRequest.Builder.timeout(...)`. Decide what a slow peer does to the client response (fail, or succeed and log), and write it down. Test with a peer that sleeps longer than the timeout.
- **Done when**: the test passes, and no request waits longer than the timeout.

### 6.5 Add backpressure
- **What**: limit in-flight requests with a `Semaphore`, and return `503` with `Retry-After` when full.
- **Why**: without a limit, overload makes every request slower until everything times out. A limit keeps accepted requests fast.
- **How**: use `tryAcquire()` (non-blocking), and release in a `finally`. Run `LoadGen` above capacity, with and without the limit. Plot p99 against offered load.
- **Done when**: latency stays bounded with the limit, and grows without it.

### 6.6 Return success on a quorum
- **What**: reply once a majority of nodes (including this one) have acknowledged, and let the rest finish in the background.
- **Why**: the slowest node no longer sets your latency. This is the idea behind `docs/raft-roadmap.md`.
- **How**: with 3 nodes, a majority is 2. Count acknowledgements as futures complete. Be clear about what happens when the background replication fails (the cluster is now inconsistent, and this roadmap does not fix that).
- **Done when**: write latency tracks the second-fastest node.

### 6.7 Inject failures
- **What**: kill a node during a `LoadGen` run (`start.sh` runs three).
- **Why**: systems behave differently when something breaks, and you want to see it before users do.
- **How**: run `kill -9 <pid>` on one node mid-run. Record errors, latency spikes and recovery. Restart the node and check its data.
- **Done when**: you have a short description of what clients saw.

**Exit check:** write latency with 3 nodes is close to the slowest quorum member, not the sum of all peers.

---

## Phase 7: Pull it together

### 7.1 Add a regression benchmark script
- **What**: one command that runs the JMH suite and `LoadGen`, and writes a results table.
- **Why**: it catches a slowdown the moment it happens.
- **How**: a shell script that builds, runs with your chosen settings, writes a dated file, and compares with a stored baseline. Flag a drop larger than your measured variance from Task 0.3.
- **Done when**: one command produces the table, and a deliberate slowdown gets flagged.

### 7.2 Add a JFR recording option to `start.sh`
- **What**: an environment variable (for example `TOYKV_JFR=1`) that adds `-XX:StartFlightRecording`.
- **Why**: profiling should be a one-line switch.
- **Done when**: with the variable set, each node writes a `.jfr` file.

### 7.3 Add basic metrics
- **What**: counters and a latency histogram per operation (`LongAdder` plus fixed buckets), on `GET /metrics`.
- **Why**: production systems need this. It also reuses what you learned in 4.2.
- **How**: measure the overhead of the metrics with a benchmark before and after.
- **Done when**: `/metrics` shows counts and percentiles, and the overhead is known.

### 7.4 Write the final report
- **What**: a document with, for each phase: the change, the before and after numbers, and what surprised you.
- **Why**: writing it is how you check that you understood your own results.
- **How**: include the changes that did not help.
- **Done when**: someone else could follow your reasoning.

---

## Common beginner mistakes

| Mistake | Why it hurts | Fix |
|---|---|---|
| Timing with `System.nanoTime()` in a loop | No warmup, and the JIT may delete the code | Use JMH. |
| Trusting one run | Noise looks like a result | Run several forks and read the error column. |
| Reporting only the average | Hides the slow tail | Report p50, p99 and max. |
| Changing two things at once | You cannot tell which one helped | One change per measurement. |
| Benchmarking with other apps open | Unstable CPU and disk | Close them, and plug in the laptop. |
| Fixing before profiling | You optimize the wrong thing | Do Phase 1 before Phase 3. |
| Benchmarking an empty store | Reads hit nothing, and files are tiny | Pre-load realistic data. |
| Ignoring fsync | It may be 90% of write time | Always state the sync setting. |
| Test passes once | Races are rare | Repeat, and break the code on purpose. |
| Running the load generator on the same machine unnoticed | They compete for CPU | Note it, or use a second machine. |
| Leaving profiling code in the commit | It changes the numbers | Use a throwaway branch. |

## Working rules
- Change one thing at a time, and benchmark before and after. Commit each pair together.
- Keep every correctness test from Phase 2 passing after every change.
- Benchmark on a quiet machine, with the same data size and fsync setting each time.
- Keep rejected experiments in a note, with their numbers.
- A negative result is still a result. Write it down.

## References
- JMH samples (read these in order, they are short): https://github.com/openjdk/jmh/tree/master/jmh-samples
- jcstress: https://github.com/openjdk/jcstress
- JFR guide: https://docs.oracle.com/en/java/javase/21/jfapi/
- JDK Mission Control: https://www.oracle.com/java/technologies/jdk-mission-control.html
- async-profiler (optional): https://github.com/async-profiler/async-profiler
- Gil Tene, "How NOT to Measure Latency" (talk on percentiles and coordinated omission)
- *Java Concurrency in Practice*, Goetz et al. (chapters on locking, cancellation and performance)
- *The Art of Multiprocessor Programming*, Herlihy and Shavit (linearizability)
- JEP 444 (virtual threads) and JEP 491 (synchronizing virtual threads without pinning)
- Brendan Gregg, "Systems Performance" (methodology chapters)
