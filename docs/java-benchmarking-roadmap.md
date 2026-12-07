# Java Benchmarking Roadmap (using ToyKV)
A step-by-step path from "run a load test" to "trust a number". Benchmarking answers **how fast is it, and did my change make it faster?** It does not answer *why*. For that, see the [profiling roadmap](java-profiling-roadmap.md).

Each step teaches **one thing**, has **one task**, and ends with a **done when** check. Do the steps in order.

Related: [debugging roadmap](java-debugging-roadmap.md).

## Rules
1. One step at a time. Do not read ahead.
2. Measure, change one thing, measure again.
3. Anything marked *(hypothesis)* is a guess from reading the code. Test it before believing it.
4. Write results in `docs/perf-log.md` (template at the end).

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
- [Part 1: Measuring a running node (macrobenchmarks)](#part-1-measuring-a-running-node-macrobenchmarks)
- [Part 2: Microbenchmarks (JMH)](#part-2-microbenchmarks-jmh)
- [Part 3: Keep the numbers honest](#part-3-keep-the-numbers-honest)
- [Notebook template](#notebook-template)
- [Pitfalls](#pitfalls)
- [Tools to install](#tools-to-install-as-you-reach-them)

---

## Concepts
Read this section once before Part 1. Come back to it when a number looks strange.

### What a benchmark is
A benchmark is a **controlled experiment**. You fix the workload, the environment and the code version, run the program, and record a number. You then change exactly one variable and run it again. The difference between the two numbers is the result.

A benchmark produces a measurement. It does not explain the measurement. If W1 is slow, the benchmark tells you it is slow. A profiler tells you which line is responsible.

### Two kinds of benchmark
| | Macrobenchmark | Microbenchmark |
| :--- | :--- | :--- |
| Measures | A whole system: HTTP request to disk and back. | One small method or class. |
| Tool | `wrk`, `oha`, `hey`, a custom client. | JMH. |
| Question | "How many PUTs per second can a node take?" | "How many ns does `RecordCodec.encode` take?" |
| Strength | Realistic. Includes the network, OS, disk, GC, locks. | Precise. Isolates one piece. |
| Weakness | Many things change at once. Hard to say why. | Can be unrealistic. A fast method may not matter in the real path. |

Use both. Macro first, to find which workloads matter. Micro second, to tune one hot piece. A 20% gain in a method that takes 1% of request time is a 0.2% gain overall.

### What to measure
**Throughput** is operations completed per second (ops/s). It tells you capacity.

**Latency** is the time one operation takes from request to response. It tells you what a user feels. It is a distribution, not one number, so report **percentiles**:

| Percentile | Meaning |
| :--- | :--- |
| p50 (median) | Half of requests are faster than this. |
| p99 | 1 in 100 requests is slower than this. |
| p99.9 | 1 in 1000 is slower. Often caused by GC, compaction or fsync spikes. |
| max | The worst request. Noisy, but useful for spotting stalls. |

**Why not the average?** Suppose 99 requests take 1 ms and 1 takes 1000 ms. The average is about 11 ms, which describes nobody. Averages also cannot be combined across runs correctly. Percentiles can be read directly. Also never average percentiles across machines or runs. Merge the underlying histograms (HdrHistogram) instead, or compare run by run.

**Throughput and latency are linked.** Little's law: `concurrency = throughput × latency`. With 32 connections and 2 ms latency, the ceiling is 16,000 ops/s. If you add connections and throughput does not rise, latency must rise. That means something is saturated (disk, lock, CPU). The knee of that curve is the most useful result of a load test.

**Resource use** matters too: CPU %, memory, disk IO, allocation rate (bytes/s), GC pause time. A benchmark that is 5% faster but allocates 3x more may be a worse change.

### Why Java benchmarks are hard
Java code does not run at one fixed speed. Several effects change the result over time.

**1. Warm-up and the JIT.** The JVM starts by interpreting bytecode. It counts how often methods run, then compiles hot ones with C1 (fast, light optimization) and later C2 (slow to compile, heavy optimization). The same method can be 10 to 100 times faster after C2. Class loading, the empty page cache and lazy initialization add to the slow start. Rule: **throw away the warm-up and measure the steady state.** Also measure startup separately if it matters (ToyKV recovery time does).

**2. JIT tricks that break naive timing.** In a hand-written loop with `System.nanoTime()`:
- *Dead-code elimination:* if the result is unused, the JIT removes the call. You time an empty loop.
- *Constant folding:* if the input is a constant, the JIT computes the answer once at compile time.
- *Loop optimizations:* the JIT unrolls, hoists or vectorizes your loop, so it no longer matches real use.
- *On-stack replacement:* the loop gets compiled while running, so the first iterations differ from the rest.

JMH exists to avoid these (it uses `Blackhole`, `@State` inputs and separate forks).

**3. Profile pollution.** The JIT optimizes for the types and branches it has seen. If one JVM runs benchmark A and then benchmark B, B may be slow because the JIT's assumptions came from A. JMH runs each benchmark in a fresh JVM (a **fork**) to avoid that.

**4. Garbage collection.** Allocation causes GC pauses at unpredictable times. A short benchmark may include zero GCs in one run and three in the next. Fix the heap size (`-Xms` equal to `-Xmx`) and run long enough to include normal GC behavior.

**5. The OS and the hardware.** The page cache decides whether a read hits memory or disk. CPU frequency scaling, thermal throttling, other processes, a laptop on battery and noisy neighbors in a VM all shift results. ToyKV calls fsync on every write, so **disk type and filesystem can change W1 by orders of magnitude** (tmpfs vs NVMe vs HDD). Always record them.

### Closed loop vs open loop, and coordinated omission
A **closed-loop** load generator sends a request, waits for the response, then sends the next. If the server stalls for 2 seconds, the client sends nothing for 2 seconds. Only one slow request is recorded, and the thousands of requests that *would* have arrived during the stall are never counted. The p99 looks fine. This error is called **coordinated omission**.

An **open-loop** (fixed-rate) generator sends at a schedule, such as 5,000 requests/s, regardless of replies. It measures latency from the **intended** send time. Stalls then show up as many slow requests, as a real user population would experience.

| Use | When |
| :--- | :--- |
| Closed loop | Finding maximum throughput. |
| Open loop (fixed rate) | Measuring latency, especially tail latency. |

### Statistics you need
- **One run proves nothing.** Run-to-run variation is normal. Repeat each measurement at least 3 times and keep all values.
- **Report the median and the spread** (min to max, or standard deviation). JMH reports a `±` error, which is a confidence interval across iterations.
- **A change is real only if the gain is larger than the variance.** A 3% gain with ±5% noise is nothing.
- **Compare like with like.** Same machine, same data size, same cache state, same JVM flags, same time of day if you share hardware.
- **Do not cherry-pick.** Reporting the best run overstates the result and hides instability.

### Designing a workload
A workload is a recipe: operation mix, key distribution, value size, data set size, concurrency, duration. Each choice matters for ToyKV:
- **Operation mix.** Reads are served from the keydir plus one `pread`. Writes take a lock and fsync. They stress different things.
- **Key distribution.** Uniform keys spread across segments. A hot set of keys (W4) creates many dead records and makes compaction matter.
- **Data set size.** A set that fits in the OS page cache measures memory speed. A set larger than RAM measures the disk. Say which one you tested.
- **Value size.** Small values stress per-request overhead. Large values stress copying and IO bandwidth.
- **Concurrency.** Vary it. A single number at one concurrency hides the saturation point.

### A good benchmarking workflow
1. Write a **hypothesis** ("fsync under the write lock caps W1 at about N ops/s").
2. Fix the **environment** and write it down.
3. Run a **baseline** (3 runs, after warm-up).
4. Make **one change**.
5. Run again under the same conditions.
6. Compare against the variance. Keep or revert.
7. Record everything in `docs/perf-log.md`.

When a number surprises you, do not guess. Take a profile (see the [profiling roadmap](java-profiling-roadmap.md)).

---

## Part 1: Measuring a running node (macrobenchmarks)
Goal: numbers you can trust. This part is method, not tools.

### Step 1.1: Record your machine
**Concept:** disk and CPU change results by orders of magnitude. ToyKV calls fsync on every write, so disk type matters most.
**Do:** note CPU model and cores, disk type (HDD, SSD, NVMe), filesystem, and whether `data/` is on tmpfs.
**Done when:** it is written at the top of `docs/perf-log.md`.

### Step 1.2: Make runs repeatable
**Concept:** change nothing between runs except the one thing you test.
**Do:** write `bench/run-node.sh`. It wipes `data/8080`, starts the jar with fixed flags (`-Xms512m -Xmx512m`), and prints the PID.
**Done when:** two runs of the script give the same starting state.

### Step 1.3: Throughput vs latency
**Concept:** throughput is operations per second. Latency is time per operation, shown as percentiles (p50, p99, p99.9). Averages hide slow requests.
**Do:** install `wrk`, `oha` or `hey`. Run a short GET load and read the percentile output.
**Done when:** you can read p50 and p99 from the output.

### Step 1.4: Warm-up
**Concept:** the first seconds are slow (JIT compilation, class loading, empty page cache). Do not measure them.
**Do:** run the same load three times in a row without restarting. Compare run 1 to run 3.
**Done when:** you can see the warm-up effect in your numbers.

### Step 1.5: Variance
**Concept:** one run proves nothing. Report the median and the spread.
**Do:** repeat each measurement 3 times.
**Done when:** you record all 3 values, not only the best.

### Step 1.6: Coordinated omission
**Concept:** a client that waits for a slow reply also stops sending. This hides tail latency. Prefer a fixed request rate for latency tests.
**Do:** read about it (Gil Tene's talks). Then use a fixed-rate option in your load tool (for example `wrk2`, or `oha -q`).
**Done when:** you can explain why p99 differs between a closed-loop and a fixed-rate run.

### Step 1.7: Define the workloads
**Do:** write these in `docs/perf-log.md`.

| Name | Workload |
| :--- | :--- |
| W1 | 100% PUT, 100-byte values, 1M distinct keys |
| W2 | 100% GET on a preloaded 1M-key dataset |
| W3 | 95% GET, 5% PUT |
| W4 | PUT to a hot set of 10 keys (creates many dead records) |
| W5 | 3-node cluster, PUT through one node |

**Done when:** each workload has a script in `bench/`.

### Step 1.8: Baseline
**Do:** run W1 to W3 with 1, 8, 32 and 128 connections. Record throughput, p50, p99, p99.9. Three runs each.
**Done when:** you have a table of numbers with the exact commands.

### Step 1.9: The fsync ceiling (hypothesis)
**Guess:** `Bitcask.put` fsyncs while holding the write lock, so W1 stops scaling after a few connections.
**Do:** look at W1 throughput vs connections. Count fsyncs with `strace -f -c -e trace=fdatasync -p <pid>`. Repeat with `data/` on tmpfs.
**Done when:** you can say whether W1 is limited by the disk. (To see *where* the time goes, confirm with a lock profile: [profiling roadmap](java-profiling-roadmap.md), step 1.4.)

### Step 1.10: Cost of logging
**Do:** run W2 with `TOYKV_LOG_LEVEL` set to `INFO`, `WARN` and `DEBUG`. Do not change code.
**Done when:** you have the throughput difference between the three.

### Step 1.11: Cost of replication, startup and compaction
**Do:** one measurement each.
- Compare W1 on one node with W5 on three nodes.
- Time startup with 100k, 1M and 5M keys, with and without a prior `compact()`. The `Store opened ... tookMs=` log line shows it.
- Run W4, then `compact()`. Read `Compaction finished reclaimedBytes=... tookMs=...`.

**Done when:** you have one number for each.

**Part 1 checkpoint:** a table of throughput and p99 for every workload, plus one sentence on what limits each (disk, lock, CPU or network).

---

## Part 2: Microbenchmarks (JMH)
Goal: time one small method accurately.

### Step 2.1: Why not `System.nanoTime()`
**Concept:** the JIT can remove unused results, fold constants, and has not compiled the code yet. Hand-made timing loops give wrong answers. JMH handles these.
**Do:** add JMH (`jmh-core`, `jmh-generator-annprocess`, 1.37) in a separate Maven profile so it stays out of the jar.
**Done when:** `mvn -P jmh package` builds a benchmark jar.

### Step 2.2: First benchmark
**Concept:** the main JMH annotations.

| Annotation | Purpose |
| :--- | :--- |
| `@Benchmark` | Marks the method to time. |
| `@State` | Holds inputs and shared objects. Scope: `Benchmark`, `Thread` or `Group`. |
| `@Setup` / `@TearDown` | Prepare and clean up state, outside the timed region. |
| `@Warmup` | Iterations to discard while the JIT compiles. |
| `@Measurement` | Iterations that count. |
| `@Fork` | Number of fresh JVMs. Use 2 or more. |
| `@BenchmarkMode` | `Throughput`, `AverageTime`, `SampleTime` (percentiles), `SingleShotTime`. |

**Do:** benchmark `RecordCodec.encode` with a 128-byte value.
**Done when:** you get ns/op with a `±` error.

### Step 2.3: Parameters
**Concept:** `@Param` runs the same benchmark with different inputs.
**Do:** vary `valueSize` over 16, 128, 1024, 16384.
**Done when:** you can describe how cost grows with size.

### Step 2.4: Allocation
**Concept:** `-prof gc` reports bytes allocated per operation. Lower allocation means less GC pressure.
**Do:** run step 2.3 with `-prof gc`.
**Done when:** you know bytes per encode.

### Step 2.5: Bad benchmarks on purpose
**Do:** write one benchmark whose result is unused, and one with a constant input. Watch the numbers become unrealistically small. Fix them with `Blackhole` and `@State` inputs.
**Done when:** you can spot these mistakes in other people's benchmarks.

### Step 2.6: More targets
**Do:** one at a time, benchmark and note the result.
- `RecordCodec.decode` from a temp file. Read the code first: each call does `channel.size()`, a header read, a body read and a copy.
- `Segment.read` with a warm page cache.
- `Bitcask.get` with 1 thread, then `@Threads(8)`. *(hypothesis: near-linear scaling.)*
- `Bitcask.put` with fsync. Expect `force` to dominate.
- `HintFile.read` vs `Bitcask.scan` on the same data.

**Done when:** you have a results table with `±` and allocation per op, stable across 3 forks.

**Part 2 checkpoint:** every JMH number has an error bar, an allocation figure and at least 2 forks behind it.

---

## Part 3: Keep the numbers honest

### Step 3.1: Fix the top bottlenecks and re-measure
**Do:** after profiling (see the [profiling roadmap](java-profiling-roadmap.md)), make one change per bottleneck. Rerun the same workloads and JMH benchmarks. Keep the change only if the gain is larger than the run-to-run variance.
**Done when:** each kept change has a before and after row in `docs/perf-log.md`.

### Step 3.2: Guard against regressions
**Do:** add a CI smoke test that fails only on large slowdowns (for example 2x), since CI hardware is noisy.
**Done when:** the test passes on `main` and fails when you add a deliberate `Thread.sleep` to `Bitcask.get`.

### Step 3.3: Write it up
**Do:** summarize what you measured, changed, and the before and after numbers in `docs/perf-log.md`.
**Done when:** someone else can rerun your commands and get similar numbers.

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
- Measuring warm-up and calling it steady state.
- Using a closed-loop tool and reporting its p99 as the real tail latency.
- Hand-written `nanoTime` loops for microbenchmarks.
- Reporting the best of N runs.
- Changing code and JVM flags in the same experiment.
- Optimizing before profiling. The write path is probably fsync-bound, so tuning `RecordCodec.encode` may change nothing.

## Tools to install (as you reach them)
| When | Tool |
| :--- | :--- |
| Part 1 | `wrk` / `wrk2` / `oha` / `hey`, `iostat`, `pidstat`, `strace` |
| Part 2 | JMH |

## References
- JMH: https://github.com/openjdk/jmh (see `jmh-samples`)
- Gil Tene, "How NOT to Measure Latency" (coordinated omission)
- HdrHistogram: https://github.com/HdrHistogram/HdrHistogram
- Brendan Gregg, the USE method: https://www.brendangregg.com/
- Related docs: `docs/bitcask-internals.md`, `docs/bitcask-roadmap.md`
