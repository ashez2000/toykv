# Java Debugging and Profiling Roadmap (using ToyKV)

A step-by-step path from "set a breakpoint" to "read a flame graph". Each step teaches **one thing**, has **one task**, and ends with a **done when** check. Do the steps in order.

## Rules

1. One step at a time. Do not read ahead.
2. Measure, change one thing, measure again.
3. Anything marked *(hypothesis)* is a guess from reading the code. Test it before believing it.
4. Write results in `docs/perf-log.md` (template at the end).

## Where things are in ToyKV

You will keep coming back to these files.

| File | What it does |
| :--- | :--- |
| `storage/RecordCodec.java` | Turns a key/value into bytes and back (with a CRC). |
| `storage/Segment.java` | Reads and appends to one log file. |
| `Bitcask.put` / `get` / `compact` / `recover` | The store itself. `put` holds `writeLock` and calls fsync. |
| `KvHandler` | HTTP handlers. Logs every request and replicates to peers. |
| `App` | Starts the HTTP server on virtual threads. |

Environment: Java 25, Maven, Linux. Log level comes from `TOYKV_LOG_LEVEL`. Data is in `data/<port>/`.

## Contents

- [Part 1: Debugging basics](#part-1-debugging-basics)
- [Part 2: Debugging a running process](#part-2-debugging-a-running-process)
- [Part 3: Measuring performance](#part-3-measuring-performance)
- [Part 4: Microbenchmarks (JMH)](#part-4-microbenchmarks-jmh)
- [Part 5: Profiling with JFR](#part-5-profiling-with-jfr)
- [Part 6: Flame graphs and the OS](#part-6-flame-graphs-and-the-os)
- [Part 7: Hard bugs](#part-7-hard-bugs)
- [Part 8: Make it a habit](#part-8-make-it-a-habit)

---

## Part 1: Debugging basics

Goal: stop guessing. Stop on the exact line and look at the state.

### Step 1.1: Build and run

**Concept:** you need a repeatable way to start the app.

**Do:**
```bash
mvn clean package
java -jar target/toykv-1.0-SNAPSHOT.jar 8080
curl -X PUT -d alice localhost:8080/kv/user
curl localhost:8080/kv/user
```

**Done when:** the GET returns `alice`.

### Step 1.2: Read a stack trace

**Concept:** read from the top for the symptom. Read the `Caused by:` line at the bottom for the root cause.

**Do:** in a scratch copy of `RecordCodec.encode`, change `keyLen` to `key.length + 1`. Run `mvn test`. Read the failure output. Then revert the change.

**Done when:** you can name the file and line where the failure started, not just where it was reported.

### Step 1.3: Line breakpoint and stepping

**Concept:** a breakpoint pauses the program. Then you step one line at a time.

| Action | Meaning |
| :--- | :--- |
| Step over | Run this line, stay in this method. |
| Step into | Enter the method called on this line. |
| Step out | Finish this method, return to the caller. |

**Do:** in IntelliJ, put a breakpoint in `KvHandler.handlePut` and run the app in debug mode. Send the PUT from step 1.1. Step into `Store.set`, `Bitcask.put`, `RecordCodec.encode`, `Segment.append`.

**Done when:** you have written down `recordOffset`, `valueOffset` and `record.length` for that PUT.

### Step 1.4: Inspect values

**Concept:** you can look at, and compute, values while paused (Variables panel, Watches, Evaluate Expression).

**Do:** while paused in `Segment.append`, evaluate `record.length` and add a watch on `size`.

**Done when:** you can read any local variable without adding a print statement.

### Step 1.5: Check the bytes on disk

**Concept:** the file on disk must match what the code says.

**Do:** run `xxd data/8080/000001.log`. Find the 4-byte CRC, 8-byte timestamp, key length, value length, flags, key and value. The header is `RecordCodec.HEADER_SIZE` (21 bytes).

**Done when:** you can say exactly which bytes one PUT added to the file.

### Step 1.6: Conditional breakpoint

**Concept:** stop only when a condition is true. This is how you stop inside a loop.

**Do:** debug `BitcaskTest.dataSurvivesReopen`. In `Bitcask.scan`, add the condition `entry.key().equals("b")`.

**Done when:** the program stops only for key `b`.

### Step 1.7: Logpoint

**Concept:** a breakpoint that prints instead of stopping. No code edit needed.

**Do:** add a logpoint in `Segment.append` that prints `size`. Compare with running at `TOYKV_LOG_LEVEL=DEBUG`.

**Done when:** you can print a value from running code without changing the source.

### Step 1.8: Exception breakpoint

**Concept:** stop where an exception is thrown, even if the code catches it.

**Do:** enable a breakpoint on `ClosedChannelException` and run all of `BitcaskTest`.

**Done when:** you know whether it is ever thrown. (It should only happen in the compaction race in Part 2.)

### Step 1.9: Try code in jshell

**Concept:** call a method without starting the app.

**Do:**
```bash
jshell --class-path target/classes
```
Then call `RecordCodec.encode(new Entry("k", "v".getBytes(), 1L, false))` and print the bytes.

**Done when:** the bytes match what you saw with `xxd`.

**Part 1 checkpoint:** you can stop on a specific key in a loop and explain, with offsets, what one PUT writes to disk.

---

## Part 2: Debugging a running process

Goal: debug a program you did not start from the IDE.

### Step 2.1: Remote debugging

**Concept:** the JVM can accept a debugger over a socket (JDWP).

**Do:**
```bash
java -agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=localhost:5005 \
     -jar target/toykv-1.0-SNAPSHOT.jar 8080
```
In IntelliJ add a "Remote JVM Debug" config for port 5005. Break in `KvHandler.route` and send a request.

**Warning:** bind to `localhost` only. An open JDWP port allows remote code execution.

**Done when:** the breakpoint hits from a process started in a terminal. (`suspend=y` pauses at startup, which lets you debug `Bitcask.recover`.)

### Step 2.2: Thread dump

**Concept:** a thread dump is a snapshot of what every thread is doing. Thread states: `RUNNABLE`, `BLOCKED`, `WAITING`, `TIMED_WAITING`.

**Do:** with the node under load, run `jcmd <pid> Thread.print`. Find the request threads.

**Done when:** you can point at a `RUNNABLE` thread and a `BLOCKED` thread.

### Step 2.3: Find who holds a lock

**Concept:** a `BLOCKED` thread waits for a monitor. The dump names the thread that holds it.

**Do:** under a PUT load, find who holds the `writeLock` monitor in `Bitcask.put` and who waits for it. Take 3 dumps, 1 second apart, and compare.

**Done when:** you can say "thread A holds `writeLock`, threads B and C wait for it".

### Step 2.4: Virtual threads in dumps

**Concept:** `jstack` does not list virtual threads. A different command does.

**Do:**
```bash
jcmd <pid> Thread.dump_to_file -format=json /tmp/threads.json
```

**Done when:** you can find a virtual thread handling a request in the file.

### Step 2.5: Recognize a deadlock

**Concept:** two threads each hold a lock the other needs. The dump says so.

**Do:** in a scratch file (not in the repo), write two threads that take two locks in opposite order. Run `jstack` and read "Found one Java-level deadlock".

**Done when:** you can read the deadlock report and name the two locks. Delete the scratch code.

### Step 2.6: Reproduce a race

**Concept:** a race only appears when threads interleave in a certain way. You reproduce it by running many threads many times.

**Do:** `Bitcask.get` retries on `ClosedChannelException` when `compact()` closes a segment mid-read. Write a throwaway test: N threads call `get` in a loop while one thread calls `compact()` repeatedly. Add a counter in the `catch` block.

**Done when:** the counter is above zero and no reader got a wrong value or an exception.

### Step 2.7: Heap dump

**Concept:** a heap dump shows every object in memory. *Shallow size* is the object itself. *Retained size* is everything freed if it were removed.

**Do:** load 500k keys, then `jcmd <pid> GC.heap_dump /tmp/toykv.hprof`. Open it in VisualVM or Eclipse MAT. Find the retained size of the `keyDir` map.

**Done when:** you can state the memory cost per key. (All keys must fit in memory. That is the limit of the Bitcask design.)

### Step 2.8: Out of memory on purpose

**Concept:** the JVM can save a heap dump when it runs out of memory.

**Do:** run with `-Xmx64m -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/tmp`. Load keys until it dies. Open the dump.

**Done when:** the dump shows what filled the heap.

### Step 2.9: Debug from a terminal with jdb

**Concept:** `jdb` is the command-line debugger. It helps on servers with no GUI.

**Do:** attach to the JDWP port, run `stop in io.github.ashez2000.toykv.storage.Bitcask.put`, send a PUT, then `locals`.

**Done when:** you see the local variables of `put` in the terminal.

### Step 2.10: Test a suspected bug (hypothesis)

**Concept:** form a guess, then try to prove it wrong.

**Guess:** in `Bitcask.put` the timestamp is taken before `synchronized (writeLock)`. Two writers on one key may append in the opposite order from their timestamps. After a restart, `scan` keeps the larger timestamp, so the value could change.

**Do:** run two writers with different values on one key for a few seconds. Record `get`, close, reopen, `get` again.

**Done when:** you either reproduced a difference (fix it by taking the timestamp inside the lock, and keep the test) or wrote down why you could not.

### Step 2.11: Crash and recover

**Concept:** recovery code only runs after a crash, so you must cause crashes to test it.

**Do:** script this 20 times: load, `kill -9 <pid>`, restart, check that every PUT that returned HTTP 201 is readable.

**Done when:** all 20 runs pass, or you have found and explained a failure.

**Part 2 checkpoint:** you can take a thread dump of a slow node and say which thread holds which lock.

---

## Part 3: Measuring performance

Goal: numbers you can trust. This part is method, not tools.

### Step 3.1: Record your machine

**Concept:** disk and CPU change results by orders of magnitude. ToyKV calls fsync on every write, so disk type matters most.

**Do:** note CPU model and cores, disk type (HDD, SSD, NVMe), filesystem, and whether `data/` is on tmpfs.

**Done when:** it is written at the top of `docs/perf-log.md`.

### Step 3.2: Make runs repeatable

**Concept:** change nothing between runs except the one thing you test.

**Do:** write `bench/run-node.sh`. It wipes `data/8080`, starts the jar with fixed flags (`-Xms512m -Xmx512m`), and prints the PID.

**Done when:** two runs of the script give the same starting state.

### Step 3.3: Throughput vs latency

**Concept:** throughput is operations per second. Latency is time per operation, shown as percentiles (p50, p99, p99.9). Averages hide slow requests.

**Do:** install `wrk`, `oha` or `hey`. Run a short GET load and read the percentile output.

**Done when:** you can read p50 and p99 from the output.

### Step 3.4: Warm-up

**Concept:** the first seconds are slow (JIT compilation, class loading, empty page cache). Do not measure them.

**Do:** run the same load three times in a row without restarting. Compare run 1 to run 3.

**Done when:** you can see the warm-up effect in your numbers.

### Step 3.5: Variance

**Concept:** one run proves nothing. Report the median and the spread.

**Do:** repeat each measurement 3 times.

**Done when:** you record all 3 values, not only the best.

### Step 3.6: Coordinated omission

**Concept:** a client that waits for a slow reply also stops sending. This hides tail latency. Prefer a fixed request rate for latency tests.

**Do:** read about it (Gil Tene's talks). Then use a fixed-rate option in your load tool (for example `wrk2`, or `oha -q`).

**Done when:** you can explain why p99 differs between a closed-loop and a fixed-rate run.

### Step 3.7: Define the workloads

**Do:** write these in `docs/perf-log.md`.

| Name | Workload |
| :--- | :--- |
| W1 | 100% PUT, 100-byte values, 1M distinct keys |
| W2 | 100% GET on a preloaded 1M-key dataset |
| W3 | 95% GET, 5% PUT |
| W4 | PUT to a hot set of 10 keys (creates many dead records) |
| W5 | 3-node cluster, PUT through one node |

**Done when:** each workload has a script in `bench/`.

### Step 3.8: Baseline

**Do:** run W1 to W3 with 1, 8, 32 and 128 connections. Record throughput, p50, p99, p99.9. Three runs each.

**Done when:** you have a table of numbers with the exact commands.

### Step 3.9: The fsync ceiling (hypothesis)

**Guess:** `Bitcask.put` fsyncs while holding the write lock, so W1 stops scaling after a few connections.

**Do:** look at W1 throughput vs connections. Count fsyncs with `strace -f -c -e trace=fdatasync -p <pid>`. Repeat with `data/` on tmpfs.

**Done when:** you can say whether W1 is limited by the disk.

### Step 3.10: Cost of logging

**Do:** run W2 with `TOYKV_LOG_LEVEL` set to `INFO`, `WARN` and `DEBUG`. Do not change code.

**Done when:** you have the throughput difference between the three.

### Step 3.11: Cost of replication, startup and compaction

**Do:** one measurement each.

- Compare W1 on one node with W5 on three nodes.
- Time startup with 100k, 1M and 5M keys, with and without a prior `compact()`. The `Store opened ... tookMs=` log line shows it.
- Run W4, then `compact()`. Read `Compaction finished reclaimedBytes=... tookMs=...`.

**Done when:** you have one number for each.

**Part 3 checkpoint:** a table of throughput and p99 for every workload, plus one sentence on what limits each (disk, lock, CPU or network).

---

## Part 4: Microbenchmarks (JMH)

Goal: time one small method accurately.

### Step 4.1: Why not `System.nanoTime()`

**Concept:** the JIT can remove unused results, fold constants, and has not compiled the code yet. Hand-made timing loops give wrong answers. JMH handles these.

**Do:** add JMH (`jmh-core`, `jmh-generator-annprocess`, 1.37) in a separate Maven profile so it stays out of the jar.

**Done when:** `mvn -P jmh package` builds a benchmark jar.

### Step 4.2: First benchmark

**Concept:** `@Benchmark`, `@State`, `@Setup`, `@Warmup`, `@Measurement`, `@Fork`.

**Do:** benchmark `RecordCodec.encode` with a 128-byte value.

**Done when:** you get ns/op with a `±` error.

### Step 4.3: Parameters

**Concept:** `@Param` runs the same benchmark with different inputs.

**Do:** vary `valueSize` over 16, 128, 1024, 16384.

**Done when:** you can describe how cost grows with size.

### Step 4.4: Allocation

**Concept:** `-prof gc` reports bytes allocated per operation.

**Do:** run step 4.3 with `-prof gc`.

**Done when:** you know bytes per encode.

### Step 4.5: Bad benchmarks on purpose

**Do:** write one benchmark whose result is unused, and one with a constant input. Watch the numbers become unrealistically small. Fix them with `Blackhole` and `@State` inputs.

**Done when:** you can spot these mistakes in other people's benchmarks.

### Step 4.6: More targets

**Do:** one at a time, benchmark and note the result.

- `RecordCodec.decode` from a temp file. Read the code first: each call does `channel.size()`, a header read, a body read and a copy.
- `Segment.read` with a warm page cache.
- `Bitcask.get` with 1 thread, then `@Threads(8)`. *(hypothesis: near-linear scaling.)*
- `Bitcask.put` with fsync. Expect `force` to dominate.
- `HintFile.read` vs `Bitcask.scan` on the same data.

**Done when:** you have a results table with `±` and allocation per op, stable across 3 forks.

---

## Part 5: Profiling with JFR

Goal: see where time and memory go in a real node, with low overhead.

### Step 5.1: Record

**Concept:** Java Flight Recorder (JFR) is a built-in, low-overhead profiler.

**Do:**
```bash
java -XX:StartFlightRecording:filename=/tmp/toykv.jfr,settings=profile \
     -jar target/toykv-1.0-SNAPSHOT.jar 8080
```
Or attach to a running node:
```bash
jcmd <pid> JFR.start name=run1 settings=profile duration=60s filename=/tmp/run1.jfr
```

**Done when:** you have a `.jfr` file after running W2 for 60 seconds.

### Step 5.2: Read it from the terminal

**Do:**
```bash
jfr summary /tmp/run1.jfr
jfr print --events jdk.ExecutionSample /tmp/run1.jfr | head
```

**Done when:** you can see sampled stack traces.

### Step 5.3: Self time vs total time

**Concept:** self time is time spent in the method itself. Total time includes callees.

**Do:** open the file in JDK Mission Control, go to Method Profiling, and list the top 5 methods by self time for W2.

**Done when:** you compared the list with your guess from reading `Bitcask.get`.

### Step 5.4: Lock contention

**Do:** record W1. Open the Java Monitor Blocked view. Find `writeLock` and its blocked time.

**Done when:** this confirms or refutes step 3.9.

### Step 5.5: File I/O events

**Concept:** JFR hides short events by default.

**Do:** record W1 with `jdk.FileForce#threshold=0ms` and count fsyncs per second.

**Done when:** you know fsync count and typical duration.

### Step 5.6: Allocation

**Do:** in the Memory view, list the top allocation sites during W2. *(hypothesis: `ByteBuffer.allocate` in `Segment.read`, and `String` conversions.)*

**Done when:** you verified or rejected that guess.

### Step 5.7: GC logs

**Concept:** GC pauses and allocation rate affect latency. G1 is the default in Java 25.

**Do:** add `-Xlog:gc*:file=/tmp/gc.log:time,uptime`. Read young collections per minute and the worst pause. Repeat with a smaller and a larger `-Xmx`.

**Done when:** you can state the allocation rate and worst pause.

### Step 5.8: Profiler overhead

**Do:** run W2 with and without JFR.

**Done when:** you know what JFR costs.

**Part 5 checkpoint:** you can answer "where does a GET spend its time?" and "where does a PUT?" from a recording.

---

## Part 6: Flame graphs and the OS

Goal: see native frames, time spent waiting, and what the kernel does.

### Step 6.1: Read a flame graph

**Concept:** width is the share of samples. Read bottom to top (caller to callee). Look for wide plateaus.

**Do:** install async-profiler, then:
```bash
asprof -d 30 -e cpu -f /tmp/cpu.html <pid>
```
Profile W2.

**Done when:** you have written down the top 3 plateaus.

### Step 6.2: CPU vs wall-clock

**Concept:** CPU profiles show only threads running on a core. Wall-clock profiles also show threads waiting (fsync, sockets).

**Do:**
```bash
asprof -d 30 -e wall -t -f /tmp/wall.html <pid>
```
Profile W1 and compare with its CPU graph. *(hypothesis: extra time in `FileChannel.force` and waiting for the monitor.)*

**Done when:** you can explain what the wall graph shows that the CPU graph does not.

### Step 6.3: Lock and allocation profiles

**Do:**
```bash
asprof -d 30 -e lock  -f /tmp/lock.html  <pid>
asprof -d 30 -e alloc -f /tmp/alloc.html <pid>
```
Note that `Segment.append` is also `synchronized`, so each write takes two monitors.

**Done when:** you know bytes allocated per GET and per PUT.

### Step 6.4: Syscalls with strace

**Do:**
```bash
strace -c -f -p <pid>
```
Run during W2, then W1. Expect one `pread64` per GET, and one `pwrite64` plus one `fdatasync` per PUT.

**Done when:** syscall counts match the code.

### Step 6.5: Disk-bound or CPU-bound

**Do:** run `iostat -x 1` during W1 and W2.

**Done when:** for each workload you can say whether the disk is saturated or one core is at 100%.

### Step 6.6: Virtual thread pinning (hypothesis)

**Concept:** in Java 21, a virtual thread that blocks inside `synchronized` pins its carrier thread. Since JDK 24 (JEP 491) this no longer happens for `synchronized`, so on Java 25 you should expect no pinning from `Bitcask.put`, which does disk I/O inside `synchronized` while handlers run on virtual threads. Pinning can still occur for native frames and some class initialization.

**Do:**
1. Run under W1 and record JFR; `jdk.tracePinnedThreads` was removed in JDK 24, so use the `jdk.VirtualThreadPinned` event.
2. `jfr print --events jdk.VirtualThreadPinned /tmp/run.jfr`
3. Run with `-Djdk.virtualThreadScheduler.parallelism=2` and see whether GETs stall behind PUTs.

**Done when:** pinning is confirmed or ruled out. If confirmed, try `ReentrantLock` and measure before and after.

### Step 6.7: JIT and native memory (optional)

**Do:**
- `-XX:+PrintCompilation` during the JMH encode benchmark. Find when it reaches tier 4 (C2).
- `-XX:NativeMemoryTracking=summary`, then `jcmd <pid> VM.native_memory summary`.

**Done when:** you can see heap, thread stacks and direct buffers as separate numbers.

**Part 6 checkpoint:** a ranked list of bottlenecks, each backed by a flame graph, JFR view or syscall trace.

---

## Part 7: Hard bugs

Goal: find bugs that only appear under concurrency, crashes or bad data, and prove the fix with a test.

### Step 7.1: Heisenbugs

**Concept:** a bug can vanish when you add logging or use a debugger, because timing changes. Prefer evidence that does not slow the code: JFR, counters, thread dumps.

**Done when:** you can explain why a breakpoint can hide a race.

### Step 7.2: Crash-consistency harness

**Do:** script it. Start the node. A client records each PUT that got HTTP 201. `kill -9` at a random time. Restart and check every acknowledged key. Run 200 iterations.

**Done when:** 200 runs pass. Any failure is a durability bug.

### Step 7.3: Crash during compaction

**Do:** in the debugger, suspend all threads at each phase of `Bitcask.runCompaction` (after `merged.sync()`, after `merged.moveTo(...)`, mid-`install`). Then `kill -9`, restart, and check the data.

**Done when:** `finishInterruptedCompaction` gives correct data in every case.

### Step 7.4: Corrupt files

**Do:** in a test, truncate a valid segment at every byte offset, and flip each byte in turn. After reopen there must be no exception, earlier records must be intact, and the store must accept writes.

**Done when:** it passes for all offsets. This extends `tornTailIsTruncatedOnRecoveryAndStoreStaysWritable` and `corruptRecordIsIgnoredByRecovery`.

### Step 7.5: Race tests with latches

**Concept:** `CountDownLatch` or `CyclicBarrier` force threads to meet at a chosen point.

**Do:** write two tests.
- Put during compaction: a key overwritten between the keydir snapshot and `install()` keeps the newer value.
- Delete during compaction: a deleted key does not reappear after restart.

**Done when:** both tests pass reliably (run each 100 times).

### Step 7.6: Memory visibility

**Concept:** without `volatile` or a lock, one thread may not see another's write. `volatile` fields here: `Segment.path`, `Segment.size`, `Bitcask.closing`.

**Do:** for each shared field in `Bitcask` and `Segment`, write down what protects it.

**Done when:** every field has an answer, and any gap has a failing test.

### Step 7.7: File descriptor leaks

**Do:** run W1 for 10 minutes and watch `ls /proc/<pid>/fd | wc -l`. Trigger `compact()` repeatedly.

**Done when:** the count stays flat apart from segment rollover and compaction.

### Step 7.8: Read the bytecode

**Do:**
```bash
javap -c -p -cp target/classes io.github.ashez2000.toykv.storage.Bitcask
```
Find `monitorenter` and `monitorexit` in `put`.

**Done when:** you know exactly which statements run inside the lock.

### Step 7.9: Disk failure injection (hypothesis)

**Guess:** `Bitcask.put` updates the keydir before `active.sync()`. If sync throws, a reader can see a value that is not durable.

**Do:** wrap `Segment` so it throws `IOException` on the Nth `force`. Call `put` and then `get`.

**Done when:** you decided what should happen and encoded it in a test.

### Step 7.10: Dead peer

**Do:** kill one node during W5. `KvHandler`'s `HttpClient` has no timeouts. Take a thread dump while a request is stuck.

**Done when:** you can explain what each thread is waiting on.

### Step 7.11: Keep a recording running

**Do:** start with `-XX:StartFlightRecording:maxage=10m,dumponexit=true,filename=/tmp/last.jfr`. Cause a slow period, then `jcmd <pid> JFR.dump`.

**Done when:** you found the cause after the fact.

**Part 7 checkpoint:** every bug has a reproducer test or a written scenario, with the root cause shown from a thread dump, stack trace or disk listing.

---

## Part 8: Make it a habit

### Step 8.1: Fix the top 3 bottlenecks

**Do:** for each one from Part 6, make one change and rerun the same workloads and JMH benchmarks. Keep the change only if the gain is larger than the run-to-run variance.

Candidates (all hypotheses until measured): fsync policy and group commit, the redundant `Segment.append` monitor, `synchronized` vs `ReentrantLock`, per-request `log.info`, parallel replication with timeouts, buffer reuse in `Segment.read`, `channel.size()` calls in `RecordCodec.decode`.

### Step 8.2: Add observability

**Do:** add a `/stats` endpoint with op counts, latency histogram, segment count, keydir size and last compaction time.

### Step 8.3: Guard against regressions

**Do:** add a CI smoke test that fails only on large slowdowns (for example 2x), since CI hardware is noisy.

### Step 8.4: Write it up

**Do:** summarize what you measured, changed, and the before and after numbers in `docs/perf-log.md`.

### Notebook template

```
## <date> <short title>
Hypothesis:
Environment: CPU / RAM / disk / filesystem / JDK / JVM flags / commit
Workload: (W1..W5, connections, duration, value size)
Command:
Result: throughput, p50, p99, p99.9 (3 runs)
Evidence: link to flame graph / JFR / strace output
Conclusion:
Next step:
```

---

## Pitfalls

- Benchmarking with `INFO` logging to a terminal. The console is slower than the store.
- Comparing runs with different data sizes, page cache states or disks.
- Reading averages instead of percentiles.
- Trusting one profiler. Cross-check a finding with a second tool.
- Optimizing before profiling. The write path is probably fsync-bound, so tuning `RecordCodec.encode` may change nothing.
- Leaving a JDWP or JMX port open on a non-local interface.
- Changing code and JVM flags in the same experiment.

## Tools to install (as you reach them)

| When | Tool |
| :--- | :--- |
| Part 1 | JDK 25, IntelliJ IDEA, `xxd` |
| Part 2 | `jcmd`, `jstack`, `jdb`, VisualVM, Eclipse MAT |
| Part 3 | `wrk` / `oha` / `hey`, `iostat`, `pidstat` |
| Part 4 | JMH |
| Part 5 | JDK Mission Control, `jfr` |
| Part 6 | async-profiler, `strace`, `perf` |
| Part 7 | `javap`, optionally `jcstress` |

For async-profiler CPU mode with kernel frames on Linux, run `sudo sysctl kernel.perf_event_paranoid=1 kernel.kptr_restrict=0`. Without that it falls back to `itimer` and omits kernel frames.

## References

- JDK tools: `jcmd`, `jfr`, `jstat`, `jdb` (JDK 25 documentation)
- async-profiler: https://github.com/async-profiler/async-profiler
- JMH: https://github.com/openjdk/jmh (see `jmh-samples`)
- jcstress: https://github.com/openjdk/jcstress
- JEP 444 (Virtual Threads), JEP 491 (Synchronize Virtual Threads without Pinning)
- Brendan Gregg, flame graphs and the USE method: https://www.brendangregg.com/
- Related docs: `docs/bitcask-internals.md`, `docs/bitcask-roadmap.md`
