# Java Debugging, Benchmarking and Profiling Roadmap (using ToyKV)

This roadmap takes you from setting breakpoints to reading flame graphs and hunting concurrency bugs. Every phase uses real code in this repo, so each technique is practiced on a system you already understand.

## How to use this roadmap

- Work the phases in order. Each phase has **concepts**, **tools**, **hands-on tasks** and a **checkpoint** you must pass before moving on.
- Keep a lab notebook in `docs/perf-log.md` (template in Phase 8). Every experiment records: hypothesis, command, result, conclusion.
- Rule for all performance work: **measure, change one thing, measure again**. Statements marked *hypothesis* below are guesses from reading the code. They are exercises, not findings.
- Suggested pace: about 10 weeks at 4 to 6 hours per week. Phases 0 to 2 take roughly 2 weeks, 3 to 5 take 4 weeks, 6 to 8 take 4 weeks.

## What ToyKV gives you to practice on

| Area | Where | Why it is a good lab |
| :--- | :--- | :--- |
| Binary record format and CRC | `storage/RecordCodec.java` | Pure functions. Ideal for breakpoints, hex inspection and JMH. |
| Positional file I/O | `storage/Segment.java` | `FileChannel` reads, appends and truncation. Visible in `strace`. |
| Single writer lock plus an fsync on every write | `Bitcask.put` / `delete` (`synchronized (writeLock)`, `active.sync()`) | Classic throughput ceiling. Shows up in profilers and in `iostat`. |
| Lock-free reads plus compaction retry | `Bitcask.get`, `Bitcask.compact` | A real race window (`ClosedChannelException` retry). Good concurrency debugging target. |
| Crash recovery | `Bitcask.recover`, `scan`, `loadHint`, `finishInterruptedCompaction` | Startup time benchmark and crash-injection tests. |
| HTTP server on virtual threads | `App` (`newVirtualThreadPerTaskExecutor`), `KvHandler` | Virtual thread pinning (Java 21), thread dumps, latency. |
| Synchronous replication to peers | `KvHandler.replicate` | Sequential `http.send` per peer inside the request. Tail-latency lab. |
| Logging in the hot path | `KvHandler` (`log.info` per request), `Bitcask` (`log.debug` per op) | Measure what logging costs. |
| Existing tests | `BitcaskTest`, `RecordCodecTest` | Starting point for debugging in the IDE and for stress tests. |

Environment: Java 21, Maven, Linux. Log level is controlled by the `TOYKV_LOG_LEVEL` environment variable (`logback.xml`). Data lives in `data/<port>/` and is git-ignored.

---

## Phase 0: Setup and a reproducible baseline (a few hours)

**Goal:** be able to build, run, load and observe ToyKV the same way every time.

**Tools to install**

| Purpose | Tool |
| :--- | :--- |
| JDK tools | Full JDK 21 (provides `jcmd`, `jstack`, `jmap`, `jstat`, `jfr`, `jdb`, `javap`, `jshell`) |
| GUI | IntelliJ IDEA debugger (the repo has `.idea`), VisualVM, JDK Mission Control (JMC) |
| Load generation | `wrk` (with Lua scripts) or `oha` or `hey` |
| OS-level | `strace`, `perf`, `iostat` (sysstat), `pidstat`, `htop`, `xxd` |
| Flame graphs | async-profiler (`asprof`) |

**Tasks**

1. `mvn clean package`, start one node: `java -jar target/toykv-1.0-SNAPSHOT.jar 8080`.
2. Run the 4 curl examples from the README and confirm each one.
3. Run `mvn test` and note the time.
4. Record machine facts in your notebook: CPU model and core count, disk type (SSD, NVMe, HDD), filesystem, whether `data/` is on tmpfs. These change results by orders of magnitude, especially for fsync.
5. Make a repeatable run script `bench/run-node.sh` (outside `src`) that wipes `data/8080`, starts the jar with explicit JVM flags and prints the PID. Fix heap size (`-Xms512m -Xmx512m`) so runs are comparable.

**Checkpoint:** you can start from an empty `data/` directory, load 10,000 keys, restart and read them back.

---

## Phase 1: Beginner debugging (week 1)

**Goal:** stop using guesswork. Stop at the exact line, inspect state, and read a stack trace.

**Concepts**
- Stack traces: read bottom (cause) to top (symptom). Understand `Caused by:` chains and suppressed exceptions (`Bitcask.close` uses `addSuppressed`).
- Breakpoint types: line, conditional, exception, method, field watchpoint.
- Step over, step into, step out, run to cursor, drop frame.
- Evaluate expression and watches. Logpoints (breakpoint that logs instead of stopping).
- Logging levels and when each is appropriate (`TOYKV_LOG_LEVEL=DEBUG`).

**Tools:** IntelliJ debugger, `mvn test -Dtest=...`, `xxd`, Logback.

**Hands-on tasks**

1. **Trace a PUT end to end.** Put a breakpoint in `KvHandler.handlePut`. Send `curl -X PUT -d alice localhost:8080/kv/user`. Step into `Store.set` -> `Bitcask.put` -> `RecordCodec.encode` -> `Segment.append`. Write down the values of `recordOffset`, `valueOffset` and `record.length`.
2. **Verify the record format by hand.** After step 1, run `xxd data/8080/000001.log`. Locate the 4-byte CRC, 8-byte timestamp, key length, value length, flags, key and value. Match them to `RecordCodec.HEADER_SIZE` (21 bytes).
3. **Debug a test.** Debug `BitcaskTest.tornTailIsTruncatedOnRecoveryAndStoreStaysWritable` in the IDE. Break in `Bitcask.scan` where `offset < segment.size()` and watch `offset` and `segment.size()`.
4. **Conditional breakpoint.** In `Bitcask.scan`, break only when `entry.key().equals("b")`. Use `BitcaskTest.dataSurvivesReopen`.
5. **Exception breakpoint.** Enable "break on `ClosedChannelException`" and run the whole test class. Note whether it is ever thrown (it should only appear under the compaction race, see Phase 2).
6. **Logpoints instead of log lines.** Add a logpoint on `Segment.append` printing `size` without editing code. Compare with `TOYKV_LOG_LEVEL=DEBUG` output.
7. **Break the code on purpose.** Flip one byte in `RecordCodec.encode` (for example write `keyLen` as `key.length + 1`). Run the tests, then use the debugger and the stack trace to find it. Revert it.
8. **jshell warm-up.** Use `jshell --class-path target/classes` to call `RecordCodec.encode(new Entry("k", "v".getBytes(), 1L, false))` and print the bytes.

**Checkpoint:** you can explain, with offsets, exactly what bytes one PUT adds to disk, and you can stop on a specific key in a loop without editing the code.

---

## Phase 2: Intermediate debugging (weeks 2 and 3)

**Goal:** debug running processes, threads and memory, not just code you launched from the IDE.

**Concepts**
- Remote debugging with JDWP.
- Thread states (`RUNNABLE`, `BLOCKED`, `WAITING`, `TIMED_WAITING`) and what a thread dump tells you.
- Deadlock, livelock, starvation, lost update, check-then-act race.
- Heap dump, GC roots, retained vs shallow size, leak suspects.
- Failure injection: debugging code paths that only run after a crash.

**Tools:** `jcmd`, `jstack`, `jmap`, `jdb`, VisualVM, Eclipse MAT, IntelliJ remote run config.

**Hands-on tasks**

1. **Remote debug a live node.** Start with `java -agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=localhost:5005 -jar target/toykv-1.0-SNAPSHOT.jar 8080`. Attach IntelliJ ("Remote JVM Debug"). Break in `KvHandler.route` and step through a request. Use `suspend=y` to debug `Bitcask.recover` during startup. (Bind to `localhost` only. A JDWP port is remote code execution.)
2. **Thread dumps.** With the node under load, run `jcmd <pid> Thread.print` and `jstack <pid>`. Find the request threads. Identify who holds the `writeLock` monitor and who is `BLOCKED` waiting for it. Take 3 dumps 1 second apart and compare. Also run `jcmd <pid> Thread.dump_to_file -format=json /tmp/threads.json` to see virtual threads (plain `jstack` does not list them).
3. **Reproduce the compaction read race.** `Bitcask.get` retries on `ClosedChannelException` when compaction closes a segment mid-read. Write a throwaway stress main (or a JUnit test you do not commit): N reader threads call `get` on existing keys while one thread calls `compact()` repeatedly. Add a conditional breakpoint or temporary counter in the `catch (ClosedChannelException e)` block to prove the retry path runs. Confirm no reader sees a wrong value or an exception.
4. **Hunt a suspected ordering bug (hypothesis).** In `Bitcask.put`, the timestamp is taken **before** `synchronized (writeLock)`. Two threads writing the same key can append in the opposite order from their timestamps. At runtime the keydir holds the last appended value, but `scan` on restart keeps the record with the larger timestamp. Test it: run two writers on one key with different values for a few seconds, close, reopen, and compare `get` before and after the restart. If you reproduce a difference, you found a real bug; fix it (take the timestamp inside the lock) and keep the stress test as a regression test. If you cannot reproduce it, explain why in your notebook.
5. **Force a deadlock to learn the signature.** In a scratch copy, make two locks acquired in opposite orders from two threads. Run `jstack` and read the "Found one Java-level deadlock" section. Delete the scratch code.
6. **Heap dump and analysis.** `jcmd <pid> GC.heap_dump /tmp/toykv.hprof` after loading 500k keys. Open in VisualVM or Eclipse MAT. Find how much memory the `keyDir` `ConcurrentHashMap` retains and the per-key cost (`String` + `KeyDirEntry` + node). This is the real limit of the Bitcask design: all keys must fit in memory.
7. **OOM on purpose.** Run with `-Xmx64m -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/tmp` and load until it dies. Read the dump to find the cause.
8. **Crash-recovery debugging.** Run a load, then `kill -9 <pid>` at a random time. Restart and watch the `Recovery:` log lines. Repeat 20 times in a script and check that every acknowledged PUT (HTTP 201) is readable after restart. Debug anything that is not.
9. **`jdb` basics.** Attach the command-line debugger to the JDWP port, set `stop in io.github.ashez2000.toykv.storage.Bitcask.put`, print locals. Useful on servers with no GUI.

**Checkpoint:** you can take a thread dump of a stuck or slow node and say which thread holds which lock, and you have either reproduced or ruled out the timestamp-ordering issue with evidence.

---

## Phase 3: Benchmarking fundamentals (week 4)

**Goal:** produce numbers you can trust and compare. This phase is about methodology, not tools.

**Concepts**
- Throughput (ops/s) vs latency (p50, p95, p99, p99.9, max). Averages hide tail latency.
- Warm-up: JIT compilation, class loading, page cache. First-run numbers are not steady-state.
- Closed-loop vs open-loop load. **Coordinated omission:** a closed-loop client that waits for a slow response also stops sending, so it under-reports tail latency. Prefer a fixed arrival rate for latency tests.
- Variance: run several times, report median and spread, not the best run.
- Control variables: same JVM flags, same heap, same data size, same disk, CPU frequency governor, no other busy processes.
- The OS page cache makes reads look fast. Decide whether you measure cold or warm reads, and say which.
- Durability changes everything: ToyKV calls `FileChannel.force(false)` on every write. A benchmark on tmpfs measures something very different from one on NVMe.

**Tools:** `wrk` with a Lua script (varied keys), `oha` or `hey` for quick runs, `iostat -x 1`, `pidstat -u -r -d -p <pid> 1`, a small Java load client using `java.net.http.HttpClient`.

**Hands-on tasks**

1. **Define the workloads** (write them down in `docs/perf-log.md`):
   - W1: 100% PUT, 100-byte values, 1M distinct keys.
   - W2: 100% GET on a pre-loaded 1M-key dataset, uniform keys.
   - W3: 95% GET / 5% PUT.
   - W4: PUT of a small hot key set (10 keys) to create many dead records for compaction.
   - W5: 3-node cluster, PUT through one node (includes replication).
2. **Baseline, single node, INFO logging.** Run each workload with 1, 8, 32, 128 connections. Record throughput and p50/p99/p99.9 for each. Repeat 3 times.
3. **Prove the fsync ceiling (hypothesis).** `Bitcask.put` fsyncs while holding the global write lock, so W1 throughput should be bounded by fsync latency no matter how many connections you add. Check: does W1 stop scaling after a few connections? Compare disk types or `data/` on tmpfs vs real disk. Measure fsync rate with `strace -f -c -e trace=fdatasync -p <pid>` (`force(false)` maps to `fdatasync` on Linux).
4. **Measure the cost of logging.** Run W2 with `TOYKV_LOG_LEVEL=INFO` (default, logs every request in `KvHandler`), `WARN`, and `DEBUG`. Record the difference. Do not change code yet.
5. **Measure replication cost.** Compare W1 on a single node against W5 on a 3-node cluster. Replication in `KvHandler.replicate` is sequential and synchronous, so the expected latency is roughly local time plus each peer's time (hypothesis).
6. **Measure startup (recovery) time.** Create datasets of 100k, 1M, 5M keys. Time `new Bitcask(dir)` (the `Store opened ... tookMs=` log line already reports it). Do it with and without a prior `compact()` (hint files) and chart the difference.
7. **Measure compaction.** Run W4, then time `compact()` and record reclaimed bytes (`Compaction finished reclaimedBytes=... tookMs=...`). Run W2 while compaction runs and observe latency.

**Checkpoint:** a table in your notebook with throughput and p99 for every workload and connection count, with the exact commands and environment, and a sentence saying what limits each number (disk, lock, CPU, network).

---

## Phase 4: Microbenchmarks with JMH (week 5)

**Goal:** measure small pieces of code accurately, avoiding JIT traps (dead code elimination, constant folding, missing warm-up).

**Concepts:** `@Benchmark`, `@State`, `@Setup`/`@TearDown`, `@Param`, `@Fork`, `@Warmup`, `@Measurement`, `Blackhole`, benchmark modes (`Throughput`, `AverageTime`, `SampleTime`), JMH profilers (`-prof gc`).

**Setup:** add JMH as a separate Maven profile or module so it does not bloat the fat jar. Use `org.openjdk.jmh:jmh-core` and `jmh-generator-annprocess` (current 1.37 line). Do not use plain `main` loops with `System.nanoTime()` for conclusions.

**Hands-on tasks**

1. `RecordCodec.encode`: parameterize `valueSize` over 16, 128, 1024, 16384. Report ns/op and bytes allocated per op (`-prof gc`).
2. `RecordCodec.decode` from a `FileChannel` on a pre-written temp file. Read the code first: each decode call does `channel.size()`, a header read, a body read, and copies the value twice (body buffer then `System.arraycopy`). Measure it and write down the allocation per record before deciding whether any of that matters.
3. `Segment.read` (the `Bitcask.get` hot path) with a warm page cache: ns/op vs value size. It allocates a `ByteBuffer` per call.
4. `Bitcask.get` single-threaded vs `@Threads(8)` on a pre-loaded store. Reads are lock-free apart from `ConcurrentHashMap`, so scaling should be near linear until you hit memory bandwidth or the page cache (hypothesis).
5. `Bitcask.put` with fsync on a real disk. Expect it to be dominated by `force`. Then benchmark with a temporary no-sync variant on a scratch branch to quantify what durability costs. Do not merge the no-sync variant without a configurable durability policy (see `docs/bitcask-roadmap.md`, Step 8).
6. `HintFile.read` vs scanning with `Bitcask.scan` for the same dataset (this is the micro-level view of Phase 3 task 6).
7. Intentionally write 2 bad benchmarks (result unused so the JIT removes the work; constant input so it is folded) and watch the numbers become unrealistically fast. Then fix them with `Blackhole` and `@State` inputs. This teaches you to distrust benchmark results.

**Checkpoint:** a JMH results table with error bars (`±`), allocation rates and a note on whether results are stable across 3 forks.

---

## Phase 5: Profiling fundamentals with JFR and GC logs (week 6)

**Goal:** find where time and memory go in a real running node, using tools with low overhead.

**Concepts**
- Sampling vs instrumentation profilers and their bias.
- Self time vs total time in a call tree.
- JFR events: execution samples, allocation, GC, locks, file and socket I/O, thread parking.
- GC basics: young vs old, pause time, allocation rate, promotion. G1 is the default on Java 21.

**Tools:** Java Flight Recorder, JDK Mission Control, `jfr` CLI, `-Xlog:gc*`, `jstat -gcutil <pid> 1000`, VisualVM sampler.

**Commands you will use**

```bash
# Start with JFR and GC logging
java -XX:StartFlightRecording:filename=/tmp/toykv.jfr,settings=profile \
     -Xlog:gc*:file=/tmp/gc.log:time,uptime \
     -jar target/toykv-1.0-SNAPSHOT.jar 8080

# Or attach to a running node
jcmd <pid> JFR.start name=run1 settings=profile duration=60s filename=/tmp/run1.jfr

# Inspect without the GUI
jfr summary /tmp/run1.jfr
jfr print --events jdk.ExecutionSample /tmp/run1.jfr | head
jfr print --events jdk.FileForce /tmp/run1.jfr | head
```

**Hands-on tasks**

1. Record 60 seconds of W2 (GET) under load. In JMC open "Method Profiling" and find the top 5 methods by self time. Compare with your guess from reading `Bitcask.get`.
2. Record W1 (PUT). Look at file I/O events. The default thresholds hide short events; lower them in a custom `.jfc` settings file or use `jdk.FileForce#threshold=0ms` so you see every `force`. Count fsyncs per second and their duration distribution.
3. Record W1 and open the **Lock Instances** and **Java Monitor Blocked** views. Find the `writeLock` monitor and the blocked time. This confirms or refutes the Phase 3 fsync-ceiling hypothesis.
4. **Allocation profiling.** In the JFR "Memory" tab find the top allocation sites during W2. Expect `ByteBuffer.allocate` in `Segment.read`, `String` conversions in `Store.get` and the HTTP layer (hypothesis, verify).
5. **GC log reading.** Compute allocation rate, number of young collections per minute and worst pause from `gc.log`. Re-run with `-Xmx` smaller and larger and see the effect. Try `-XX:+UseParallelGC` and `-XX:+UseZGC` for comparison and write down the throughput/latency trade-off.
6. **Overhead check.** Run W2 with and without JFR. Compare throughput to see the profiler's own cost.
7. **Logging cost, profiled.** With INFO logging on, find the share of CPU samples under `ch.qos.logback` for W2. Compare with the Phase 3 black-box result.

**Checkpoint:** you can answer "where does a GET spend its time?" and "where does a PUT spend its time?" with a JFR recording as evidence, not an opinion.

---

## Phase 6: Advanced profiling (weeks 7 and 8)

**Goal:** go below the JVM: native frames, off-CPU time, the kernel and the JIT.

**Concepts**
- Flame graphs: width = share of samples, read bottom-up, look for wide plateaus.
- CPU profiling vs wall-clock profiling vs lock profiling vs allocation profiling. Wall-clock shows threads *waiting* (fsync, sockets), which CPU profiling cannot see.
- Safepoint bias in older profilers; async-profiler avoids it via `AsyncGetCallTrace`.
- Virtual thread pinning in Java 21: a virtual thread inside `synchronized` that blocks pins its carrier thread. JEP 491 (Java 24) removes most of this, but this project targets 21.
- JIT: tiered compilation, inlining, escape analysis, deoptimization.
- Page cache, read-ahead, `fdatasync` and write amplification.

**Tools:** async-profiler (`asprof`), `perf`, `strace`, `iostat`, JITWatch, `-XX:+PrintCompilation`, `-XX:+UnlockDiagnosticVMOptions -XX:+PrintInlining`.

**Setup note for Linux:** async-profiler CPU mode with kernel frames needs `sudo sysctl kernel.perf_event_paranoid=1` and `kernel.kptr_restrict=0`. Without them it falls back to `itimer` and works without kernel frames.

**Commands**

```bash
asprof -d 30 -e cpu   -f /tmp/cpu.html   <pid>
asprof -d 30 -e wall  -t -f /tmp/wall.html <pid>     # per-thread wall clock
asprof -d 30 -e alloc -f /tmp/alloc.html <pid>
asprof -d 30 -e lock  -f /tmp/lock.html  <pid>

strace -f -tt -T -e trace=fdatasync,pwrite64,pread64 -p <pid>
iostat -x 1
```

**Hands-on tasks**

1. **CPU flame graph for W2 (GET).** Identify the share in: HTTP parsing in `com.sun.net.httpserver`, `Bitcask.get`, `Segment.read`, UTF-8 decoding, logging. Write down the top 3 plateaus.
2. **Wall-clock flame graph for W1 (PUT).** Compare it with the CPU graph. The big difference should be time in `FileChannel.force` and in waiting for the monitor (hypothesis).
3. **Lock profile for W1.** Confirm contention on `Bitcask.writeLock`. Note that `Segment.append` is also `synchronized`, so each write takes two monitors (one is redundant while `Bitcask` serializes writers).
4. **Virtual thread pinning (hypothesis).** `Bitcask.put` does blocking disk I/O (`append`, `sync`) inside `synchronized`, and request handlers run on virtual threads. Verify:
   - `java -Djdk.tracePinnedThreads=full ...` and look for pinned stack traces under W1.
   - `jfr print --events jdk.VirtualThreadPinned /tmp/run.jfr`.
   - If confirmed, measure the effect with a small carrier pool (`-Djdk.virtualThreadScheduler.parallelism=2`) and see whether concurrent GETs stall behind PUTs. A candidate fix is `ReentrantLock` instead of `synchronized`; measure before and after.
5. **Syscall view.** Use `strace -c -f -p <pid>` during W2 and W1. Count `pread64`, `pwrite64`, `fdatasync` per request. Relate them to code: one `pread` per GET (`Segment.read`), one `pwrite` plus one `fdatasync` per PUT.
6. **Recovery profile.** Profile startup of a 5M-key store without hints. Look at `RecordCodec.decode` and `channel.size()` frequency (hypothesis: one `fstat` per record). Compare with the hint path. Decide, with data, whether a bulk-read scan is worth building.
7. **Allocation flame graph.** Quantify bytes allocated per GET and per PUT (async-profiler alloc mode or JMH `-prof gc`). Identify allocations the JIT could remove with escape analysis and those it cannot.
8. **JIT inspection.** Run `-XX:+PrintCompilation` during JMH `RecordCodec.encode`. Find when it moves from tier 3 to tier 4 (C2). Use `-XX:+UnlockDiagnosticVMOptions -XX:+PrintInlining` to see whether `CRC32.update` is intrinsified.
9. **Native memory.** `-XX:NativeMemoryTracking=summary`, then `jcmd <pid> VM.native_memory summary`. Compare heap vs thread stacks vs direct buffers. Note that `FileChannel` positional reads with heap `ByteBuffer`s use a temporary direct buffer internally, so check "Other" / direct memory too.
10. **Disk-bound vs CPU-bound.** Use `iostat -x 1` while running W1 and W2 and decide for each: is the device saturated, or is a CPU core pinned at 100%?

**Checkpoint:** one prioritized list of bottlenecks, each backed by a flame graph, a JFR view or a syscall trace, with an estimated upper bound on what fixing it could gain.

---

## Phase 7: Advanced debugging (weeks 8 and 9)

**Goal:** diagnose bugs that only occur under concurrency, crashes or bad data, and prove fixes with tests.

**Concepts**
- Heisenbugs: bugs that disappear under a debugger or extra logging because timing changes.
- Happens-before and the Java Memory Model. `volatile` fields in this project: `Segment.path`, `Segment.size`, `Bitcask.closing`.
- Deterministic reproduction: seeds, fixed schedules, fault injection.
- Post-mortem: core dump, heap dump, hs_err file, JFR "continuous recording".

**Tools:** `jcstress` (concurrency stress tests), JUnit stress tests with `CountDownLatch`/`CyclicBarrier`, `javap -c -p`, a Java agent or ByteBuddy for fault injection, `-XX:+HeapDumpOnOutOfMemoryError`, `-XX:ErrorFile`, `kill -9`, `fsfreeze`/`dd` for disk faults (scratch machine only).

**Hands-on tasks**

1. **Build a crash-consistency harness.** Script: start the node, run a client that records every PUT that got HTTP 201, `kill -9` at a random moment, restart, verify every acknowledged key reads back with the last acknowledged value. Run 200 iterations. Any failure is a real durability bug.
2. **Crash during compaction.** Use a debugger breakpoint (suspend all threads) at each phase in `Bitcask.runCompaction` (after `merged.sync()`, after `merged.moveTo(...)`, mid-`install`), then `kill -9`. Restart and confirm `finishInterruptedCompaction` recovers correct data in each case. This tests the commit-point design in the class Javadoc.
3. **Torn and corrupt write fuzzing.** Take a valid segment, truncate it at every byte offset (loop in a test) and flip every byte in a record in turn. After reopen: no exception, earlier records intact, store writable. This extends `tornTailIsTruncatedOnRecoveryAndStoreStaysWritable` and `corruptRecordIsIgnoredByRecovery`.
4. **jcstress or latch-based race tests.** Write a test for "put during compaction": a key overwritten between the keydir snapshot and `install()`. Verify `keyDir.replace(from, to)` leaves the newer value. Another for "delete during compaction": a deleted key must not reappear after restart (a stale copy in the merge file plus a tombstone in a later segment; check the ordering assumption in `install`).
5. **Memory visibility audit.** For each shared field in `Bitcask` and `Segment`, write down which lock or `volatile` protects it and why each reader is safe (for example, `active` is guarded by `writeLock`, while `get` only uses the `segments` and `keyDir` concurrent maps). Present any gap you find with a failing test.
6. **Resource leak debugging.** Run the node under W1 for 10 minutes while watching `ls /proc/<pid>/fd | wc -l` and `lsof -p <pid>`. File descriptors should stay flat except at segment rollover and compaction. Trigger repeated `compact()` and make sure old segment channels are closed.
7. **Bytecode reading.** `javap -c -p -cp target/classes io.github.ashez2000.toykv.storage.Bitcask` and find the `monitorenter`/`monitorexit` pairs of `put`. Confirm exactly which statements are inside the lock.
8. **Fault injection.** Using a test seam (for example a `Segment` subclass or a wrapper that throws `IOException` on the Nth `append`/`force`), verify behavior when disk writes fail: does `put` leave the keydir pointing at data that was never written? Read `Bitcask.put`: the keydir is updated **before** `active.sync()`. Decide, and test, what should happen if the sync throws (hypothesis: a reader can see a value that is not durable).
9. **Production-style diagnostics.** Run with continuous JFR (`-XX:StartFlightRecording:maxage=10m,dumponexit=true,filename=/tmp/last.jfr`). Cause a slow period, then `jcmd <pid> JFR.dump` and find the cause after the fact.
10. **Replication failure modes.** Kill one peer during W5. Observe request latency (the `HttpClient` has no timeouts set in `KvHandler`) and the log output. Capture a thread dump while a request is stuck on a dead peer and explain what each thread is doing.

**Checkpoint:** every bug you found has a reproducer test in the repo or a documented scenario, and you can explain the root cause using a thread dump, a stack trace or a disk-state listing.

---

## Phase 8: Turning measurement into a habit (week 10)

**Goal:** make performance and debuggability part of the workflow.

**Tasks**

1. **Pick the top 3 bottlenecks** from Phase 6. For each, make one change, then re-run the exact same workloads and JMH benchmarks. Keep a change only if the improvement is larger than the run-to-run variance. Candidates the profiles may point to (all hypotheses until measured): fsync policy and group commit, the redundant `Segment.append` monitor, `synchronized` vs `ReentrantLock` on virtual threads, per-request `log.info`, parallel peer replication with timeouts, buffer reuse in `Segment.read`, `channel.size()` calls in `RecordCodec.decode` during scans.
2. **Add a JMH profile** to `pom.xml` (not part of the default build) and a `bench/` directory with the workload scripts and Lua files.
3. **Add observability:** a `/metrics` or `/stats` endpoint (op counts, latency histogram, segment count, keydir size, last compaction time) so you can see behavior without attaching tools.
4. **Add a smoke performance test** in CI that fails only on large regressions (for example a 2x slowdown on a fixed micro-workload), because CI hardware is noisy.
5. **Write the post-mortem style summary** in `docs/perf-log.md`: what you measured, what you changed, what the numbers were before and after.

**Notebook template for `docs/perf-log.md`**

```
## <date> <short title>
Hypothesis:
Environment: CPU / RAM / disk / filesystem / JDK version / JVM flags / commit hash
Workload: (W1..W5, connections, duration, value size)
Command:
Result: throughput, p50, p99, p99.9 (3 runs)
Evidence: link to flame graph / JFR / strace output
Conclusion:
Next step:
```

---

## Skills matrix (self-assessment)

| Level | You can... |
| :--- | :--- |
| Beginner | Set breakpoints, read stack traces, change log levels, debug a unit test, inspect a binary file with `xxd`. |
| Intermediate | Attach a remote debugger, read a thread dump, analyze a heap dump, reproduce a race with a stress test, run a basic load test and report percentiles. |
| Advanced | Write a correct JMH benchmark, read a JFR recording and a flame graph, identify lock contention and virtual thread pinning, use `strace`/`perf`/`iostat` to tell disk-bound from CPU-bound, build crash and fault-injection harnesses. |

## Common pitfalls to avoid

- Benchmarking with `INFO` logging to a terminal. The console is slower than the store.
- Comparing runs across different data sizes, page cache states or disks.
- Reading averages instead of percentiles.
- Trusting a profiler once. Cross-check one finding with a second tool (JFR vs async-profiler vs `strace`).
- Optimizing before profiling. The write path is likely fsync-bound, so micro-optimizing `RecordCodec.encode` may change nothing visible.
- Leaving a JDWP port or JMX port open on a non-local interface.
- Changing code and JVM flags in the same experiment.

## References

- JDK tools: `jcmd`, `jfr`, `jstat`, `jdb` (JDK 21 documentation)
- Java Flight Recorder and JDK Mission Control (OpenJDK / Oracle docs)
- async-profiler: https://github.com/async-profiler/async-profiler
- JMH: https://github.com/openjdk/jmh (see `jmh-samples`)
- jcstress: https://github.com/openjdk/jcstress
- JEP 444 (Virtual Threads) and JEP 491 (Synchronize Virtual Threads without Pinning)
- Brendan Gregg, flame graphs and the USE method: https://www.brendangregg.com/
- Related docs in this repo: `docs/bitcask-internals.md`, `docs/bitcask-roadmap.md`
