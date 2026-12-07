# Java Profiling Roadmap (using ToyKV)
A step-by-step path from "record a JFR file" to "read a flame graph". Profiling answers **why is it slow, and where does the time or memory go?** It needs a workload to look at, so first read the [benchmarking roadmap](java-benchmarking-roadmap.md) (workloads W1 to W5 are defined there).

Each step teaches **one thing**, has **one task**, and ends with a **done when** check. Do the steps in order.

Related: [debugging roadmap](java-debugging-roadmap.md).

## Rules
1. One step at a time. Do not read ahead.
2. Profile, change one thing, profile again.
3. Anything marked *(hypothesis)* is a guess from reading the code. Test it before believing it.
4. Write findings in `docs/perf-log.md` (template in the benchmarking roadmap).

## Where things are in ToyKV
| File | What it does |
| :--- | :--- |
| `storage/RecordCodec.java` | Turns a key/value into bytes and back (with a CRC). |
| `storage/Segment.java` | Reads and appends to one log file. |
| `Bitcask.put` / `get` / `compact` / `recover` | The store itself. `put` holds `writeLock` and calls fsync. |
| `KvHandler` | HTTP handlers. Logs every request and replicates to peers. |
| `App` | Starts the HTTP server on virtual threads. |

Environment: Java 25, Maven, Linux. Log level comes from `TOYKV_LOG_LEVEL`. Data is in `data/<port>/`.

## Contents
- [Concepts](#concepts)
- [Part 1: Profiling with JFR](#part-1-profiling-with-jfr)
- [Part 2: Flame graphs and the OS](#part-2-flame-graphs-and-the-os)
- [Part 3: Act on what you found](#part-3-act-on-what-you-found)
- [Pitfalls](#pitfalls)
- [Tools to install](#tools-to-install-as-you-reach-them)

---

## Concepts
Read this section once before Part 1. Come back to it when a profile confuses you.

### What profiling is
A profiler observes a running program and records **where its resources go**: CPU time, wall-clock time, memory allocations, lock waits, IO. The output is a ranked list or picture of code locations by cost.

Benchmarking says "W1 does 900 ops/s". Profiling says "78% of W1 wall time is in `FileChannel.force`, called from `Bitcask.put`". You profile **after** you have a number that is too slow, and a workload that reproduces it.

### The question comes first
There is no single "profile". Each kind answers one question:

| Question | Resource | Kind of profile |
| :--- | :--- | :--- |
| Which code burns CPU? | CPU time | CPU profile |
| Where do threads spend time, including waiting? | Wall-clock time | Wall-clock profile |
| Who creates garbage? | Heap allocation | Allocation profile |
| Which locks make threads wait? | Lock wait time | Lock / monitor profile |
| Which file or socket calls are slow? | IO time | IO events, `strace` |
| Why are GC pauses long? | GC behavior | GC log |

Pick the kind that matches your symptom. A CPU profile of a disk-bound program shows almost nothing, because the threads are asleep waiting for fsync. That is the most common beginner mistake.

### On-CPU vs off-CPU time
A thread is either **on-CPU** (executing instructions) or **off-CPU** (blocked on a lock, sleeping, waiting for disk or network).
- A **CPU profile** only samples on-CPU threads. It finds computation hot spots.
- A **wall-clock profile** samples all threads regardless of state. It finds waiting.

ToyKV's PUT path is mostly off-CPU (fsync). Its GET path is mostly on-CPU (a `pread` plus decode). You need different profiles for each.

### How profilers collect data

**Sampling.** Every N milliseconds (for example 10 ms or 20 ms) the profiler captures the stack of each thread and counts it. Over thousands of samples, a method that is on the stack 40% of the time shows up as about 40%. Sampling has **low overhead** and works on production systems. It can miss events shorter than the interval. It is statistical, so small percentages are noisy.

**Instrumentation.** The profiler rewrites code to record every method entry and exit. It gives exact call counts and **high overhead**. The overhead changes what you measure (tiny methods look expensive, and the JIT cannot inline them). Avoid it except for specific questions.

**Event-based.** The runtime emits events at interesting moments (a lock wait over 20 ms, an allocation outside the thread-local buffer, an fsync). JFR works this way. Cost is low and you get exact durations for the events you enable.

### Safepoint bias
Some older Java profilers can only take a stack sample when all threads reach a **safepoint** (a JVM-chosen pause point, often at loop ends and method returns). Hot code with no safepoints is then under-reported, and the profile blames code near the safepoint instead. JFR and async-profiler avoid this by sampling asynchronously, at arbitrary points, without waiting for a safepoint. That is why they are preferred. If a profile points at an odd place such as a loop back-edge or a `System.arraycopy` call site, suspect bias and cross-check with a second tool.

### Self time vs total time
- **Self time:** time spent in the method's own code, not counting callees.
- **Total time (inclusive):** self time plus everything it called.

`Bitcask.put` may have 95% total time and 1% self time. It is not the problem. The callee `FileChannel.force` has 90% self time. It is. Look at **self time** to find the cost, then **total time** to understand who calls it and how often.

### Flame graphs
A flame graph is a picture of all sampled stacks merged together.
- Each box is a method. The **width** is the share of samples that contained it (inclusive time).
- The **vertical axis** is the stack. The caller is below, callees are above.
- The **left to right order** is alphabetical. It has no time meaning.
- The **top edge** of a plateau is where time was actually spent (self time).

How to read one: scan for **wide plateaus at the top**. These are the methods that are on-CPU most of the time. Click a box to zoom in. Wide boxes lower in the stack with narrow things above them are just callers. Compare two graphs (before and after) to see what changed.

### Sampling error
If you take 1000 samples and a method has 10 hits (1%), the count itself has error of roughly ±30%. Big findings (more than 10%) are reliable. Small ones are noise. Profile for longer, or more times, to firm up small items.

### Observer effect and overhead
Measuring changes the program. Sampling at 10 ms usually costs 1 to 3%. JFR `profile` settings cost a few percent. Allocation and lock profiling cost more. Instrumentation can cost 10x. Always measure the overhead (Step 1.8) and profile a workload that is already in steady state (warm-up done, see the benchmarking roadmap).

### JVM-specific effects
- **JIT inlining.** A small method is inlined into its caller, so it vanishes from the stack and its cost is charged to the caller. A missing method does not mean it is free.
- **Debug info.** Without `-XX:+UnlockDiagnosticVMOptions -XX:+DebugNonSafepoints` some frames report the wrong line. async-profiler recommends this flag.
- **Native frames.** Java profilers see Java frames. Native and kernel frames (a `pread`, `futex`, `fdatasync`) need async-profiler with `perf_events` or tools such as `perf` and `strace`.
- **GC and allocation.** The cost of an allocation is small. The cost of the garbage is GC work later. A high allocation rate (bytes/s) is the thing to reduce, not the count of `new`.
- **Virtual threads.** A profile may show a virtual thread's stack while it is mounted on a carrier. Waiting virtual threads are not on a carrier, so use wall-clock profiling and JFR events to see them.

### Amdahl's law
If a part takes fraction `p` of total time and you make it `s` times faster, total speedup is `1 / ((1 - p) + p / s)`. Making a 2%-of-time method 10x faster gives about 1.02x overall. Fix the **widest** thing first. A profile is how you find it.

### The USE method
For each resource (CPU, disk, memory, network, locks) check **U**tilization (how busy), **S**aturation (how much waiting work is queued) and **E**rrors. It stops you guessing. If the disk is 100% utilized during W1, no code tweak above the disk call will help.

### A good profiling workflow
1. Reproduce the slowness with a fixed workload (from the benchmarking roadmap).
2. Check the OS first: `top`, `iostat`, `pidstat`. Is it CPU-bound, disk-bound or lock-bound?
3. Choose the profile kind that matches (table above).
4. Record in steady state for 30 to 60 seconds.
5. Find the widest plateau or the top self-time method. Write a hypothesis.
6. Cross-check with a second tool (JFR vs async-profiler vs `strace`).
7. Make **one** change. Re-measure with a benchmark, and profile again to confirm the plateau shrank.

---

## Part 1: Profiling with JFR
Goal: see where time and memory go in a real node, with low overhead.

### Step 1.1: Record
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

### Step 1.2: Read it from the terminal
**Do:**
```bash
jfr summary /tmp/run1.jfr
jfr print --events jdk.ExecutionSample /tmp/run1.jfr | head
```
**Done when:** you can see sampled stack traces.

### Step 1.3: Self time vs total time
**Concept:** self time is time spent in the method itself. Total time includes callees.
**Do:** open the file in JDK Mission Control, go to Method Profiling, and list the top 5 methods by self time for W2.
**Done when:** you compared the list with your guess from reading `Bitcask.get`.

### Step 1.4: Lock contention
**Do:** record W1. Open the Java Monitor Blocked view. Find `writeLock` and its blocked time.
**Done when:** this confirms or refutes the fsync-ceiling hypothesis (benchmarking roadmap, step 1.9).

### Step 1.5: File I/O events
**Concept:** JFR hides short events by default.
**Do:** record W1 with `jdk.FileForce#threshold=0ms` and count fsyncs per second.
**Done when:** you know fsync count and typical duration.

### Step 1.6: Allocation
**Do:** in the Memory view, list the top allocation sites during W2. *(hypothesis: `ByteBuffer.allocate` in `Segment.read`, and `String` conversions.)*
**Done when:** you verified or rejected that guess.

### Step 1.7: GC logs
**Concept:** GC pauses and allocation rate affect latency. G1 is the default in Java 25.
**Do:** add `-Xlog:gc*:file=/tmp/gc.log:time,uptime`. Read young collections per minute and the worst pause. Repeat with a smaller and a larger `-Xmx`.
**Done when:** you can state the allocation rate and worst pause.

### Step 1.8: Profiler overhead
**Do:** run W2 with and without JFR.
**Done when:** you know what JFR costs.

### Step 1.9: Keep a recording running
**Concept:** a bounded, always-on recording lets you investigate a slow period after it happened.
**Do:** start with `-XX:StartFlightRecording:maxage=10m,dumponexit=true,filename=/tmp/last.jfr`. Cause a slow period, then `jcmd <pid> JFR.dump`.
**Done when:** you found the cause after the fact.

**Part 1 checkpoint:** you can answer "where does a GET spend its time?" and "where does a PUT?" from a recording.

---

## Part 2: Flame graphs and the OS
Goal: see native frames, time spent waiting, and what the kernel does.

### Step 2.1: Read a flame graph
**Concept:** width is the share of samples. Read bottom to top (caller to callee). Look for wide plateaus.
**Do:** install async-profiler, then:
```bash
asprof -d 30 -e cpu -f /tmp/cpu.html <pid>
```
Profile W2.
**Done when:** you have written down the top 3 plateaus.

### Step 2.2: CPU vs wall-clock
**Concept:** CPU profiles show only threads running on a core. Wall-clock profiles also show threads waiting (fsync, sockets).
**Do:**
```bash
asprof -d 30 -e wall -t -f /tmp/wall.html <pid>
```
Profile W1 and compare with its CPU graph. *(hypothesis: extra time in `FileChannel.force` and waiting for the monitor.)*
**Done when:** you can explain what the wall graph shows that the CPU graph does not.

### Step 2.3: Lock and allocation profiles
**Do:**
```bash
asprof -d 30 -e lock  -f /tmp/lock.html  <pid>
asprof -d 30 -e alloc -f /tmp/alloc.html <pid>
```
Note that `Segment.append` is also `synchronized`, so each write takes two monitors.
**Done when:** you know bytes allocated per GET and per PUT.

### Step 2.4: Syscalls with strace
**Do:**
```bash
strace -c -f -p <pid>
```
Run during W2, then W1. Expect one `pread64` per GET, and one `pwrite64` plus one `fdatasync` per PUT. `strace` slows the process a lot, so use it for counts, not for timing.
**Done when:** syscall counts match the code.

### Step 2.5: Disk-bound or CPU-bound
**Do:** run `iostat -x 1` during W1 and W2.
**Done when:** for each workload you can say whether the disk is saturated or one core is at 100%.

### Step 2.6: Virtual thread pinning (hypothesis)
**Concept:** in Java 21, a virtual thread that blocks inside `synchronized` pins its carrier thread. Since JDK 24 (JEP 491) this no longer happens for `synchronized`, so on Java 25 you should expect no pinning from `Bitcask.put`, which does disk I/O inside `synchronized` while handlers run on virtual threads. Pinning can still occur for native frames and some class initialization.
**Do:**
1. Run under W1 and record JFR; `jdk.tracePinnedThreads` was removed in JDK 24, so use the `jdk.VirtualThreadPinned` event.
2. `jfr print --events jdk.VirtualThreadPinned /tmp/run.jfr`
3. Run with `-Djdk.virtualThreadScheduler.parallelism=2` and see whether GETs stall behind PUTs.

**Done when:** pinning is confirmed or ruled out. If confirmed, try `ReentrantLock` and measure before and after.

### Step 2.7: JIT and native memory (optional)
**Do:**
- `-XX:+PrintCompilation` during the JMH encode benchmark. Find when it reaches tier 4 (C2).
- `-XX:NativeMemoryTracking=summary`, then `jcmd <pid> VM.native_memory summary`.

**Done when:** you can see heap, thread stacks and direct buffers as separate numbers.

**Part 2 checkpoint:** a ranked list of bottlenecks, each backed by a flame graph, JFR view or syscall trace.

---

## Part 3: Act on what you found

### Step 3.1: Pick the top 3 bottlenecks
**Do:** from your Part 2 list, take the three widest. For each, write the hypothesis and the expected gain using Amdahl's law.
**Candidates (all hypotheses until measured):** fsync policy and group commit, the redundant `Segment.append` monitor, `synchronized` vs `ReentrantLock`, per-request `log.info`, parallel replication with timeouts, buffer reuse in `Segment.read`, `channel.size()` calls in `RecordCodec.decode`.
**Done when:** each has a written prediction.

### Step 3.2: Change one thing and profile again
**Do:** make one change, rerun the workload and the profile. Confirm the plateau shrank. Then verify the end-to-end gain with the benchmarks (benchmarking roadmap, Part 3).
**Done when:** the profile and the benchmark agree.

### Step 3.3: Add observability
**Concept:** a profiler is for investigation. Production needs always-on numbers.
**Do:** add a `/stats` endpoint with op counts, latency histogram, segment count, keydir size and last compaction time.
**Done when:** you can see a slow period in `/stats` without attaching any tool.

---

## Pitfalls
- Using a CPU profile on a program that waits (fsync, locks). Use wall-clock or lock profiles.
- Profiling before warm-up finished.
- Trusting one profiler. Cross-check a finding with a second tool.
- Reading small percentages as facts. Sampling noise is large for small counts.
- Assuming a missing method is free. It may be inlined into its caller.
- Optimizing a method with low self time because its total time is high.
- Profiling with `INFO` logging to a terminal. The console becomes the hot spot.
- Using `strace` timings as real timings. `strace` slows the process.
- Leaving a JMX port open on a non-local interface.

## Tools to install (as you reach them)
| When | Tool |
| :--- | :--- |
| Part 1 | JDK Mission Control, `jfr`, `jcmd` |
| Part 2 | async-profiler, `strace`, `perf`, `iostat` |

For async-profiler CPU mode with kernel frames on Linux, run `sudo sysctl kernel.perf_event_paranoid=1 kernel.kptr_restrict=0`. Without that it falls back to `itimer` and omits kernel frames.

## References
- JDK tools: `jcmd`, `jfr`, `jstat` (JDK 25 documentation)
- async-profiler: https://github.com/async-profiler/async-profiler
- JEP 444 (Virtual Threads), JEP 491 (Synchronize Virtual Threads without Pinning)
- Brendan Gregg, flame graphs and the USE method: https://www.brendangregg.com/
- Related docs: `docs/bitcask-internals.md`, `docs/bitcask-roadmap.md`
