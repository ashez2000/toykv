# Java Debugging Roadmap (using ToyKV)
A step-by-step path from "set a breakpoint" to "reproduce a crash-recovery bug". Each step teaches **one thing**, has **one task**, and ends with a **done when** check. Do the steps in order.

Related: [profiling roadmap](java-profiling-roadmap.md), [benchmarking roadmap](java-benchmarking-roadmap.md).

## Rules
1. One step at a time. Do not read ahead.
2. Change one thing, then check again.
3. Anything marked *(hypothesis)* is a guess from reading the code. Test it before believing it.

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
- [Part 1: Debugging basics](#part-1-debugging-basics)
- [Part 2: Debugging a running process](#part-2-debugging-a-running-process)
- [Part 3: Hard bugs](#part-3-hard-bugs)
- [Pitfalls](#pitfalls)
- [Tools to install](#tools-to-install-as-you-reach-them)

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

## Part 3: Hard bugs
Goal: find bugs that only appear under concurrency, crashes or bad data, and prove the fix with a test.

### Step 3.1: Heisenbugs
**Concept:** a bug can vanish when you add logging or use a debugger, because timing changes. Prefer evidence that does not slow the code: counters, thread dumps, or a low-overhead recording (see [profiling roadmap](java-profiling-roadmap.md), step 1.9).
**Done when:** you can explain why a breakpoint can hide a race.

### Step 3.2: Crash-consistency harness
**Do:** script it. Start the node. A client records each PUT that got HTTP 201. `kill -9` at a random time. Restart and check every acknowledged key. Run 200 iterations.
**Done when:** 200 runs pass. Any failure is a durability bug.

### Step 3.3: Crash during compaction
**Do:** in the debugger, suspend all threads at each phase of `Bitcask.runCompaction` (after `merged.sync()`, after `merged.moveTo(...)`, mid-`install`). Then `kill -9`, restart, and check the data.
**Done when:** `finishInterruptedCompaction` gives correct data in every case.

### Step 3.4: Corrupt files
**Do:** in a test, truncate a valid segment at every byte offset, and flip each byte in turn. After reopen there must be no exception, earlier records must be intact, and the store must accept writes.
**Done when:** it passes for all offsets. This extends `tornTailIsTruncatedOnRecoveryAndStoreStaysWritable` and `corruptRecordIsIgnoredByRecovery`.

### Step 3.5: Race tests with latches
**Concept:** `CountDownLatch` or `CyclicBarrier` force threads to meet at a chosen point.
**Do:** write two tests.
- Put during compaction: a key overwritten between the keydir snapshot and `install()` keeps the newer value.
- Delete during compaction: a deleted key does not reappear after restart.

**Done when:** both tests pass reliably (run each 100 times).

### Step 3.6: Memory visibility
**Concept:** without `volatile` or a lock, one thread may not see another's write. `volatile` fields here: `Segment.path`, `Segment.size`, `Bitcask.closing`.
**Do:** for each shared field in `Bitcask` and `Segment`, write down what protects it.
**Done when:** every field has an answer, and any gap has a failing test.

### Step 3.7: File descriptor leaks
**Do:** run a PUT load for 10 minutes and watch `ls /proc/<pid>/fd | wc -l`. Trigger `compact()` repeatedly.
**Done when:** the count stays flat apart from segment rollover and compaction.

### Step 3.8: Read the bytecode
**Do:**
```bash
javap -c -p -cp target/classes io.github.ashez2000.toykv.storage.Bitcask
```
Find `monitorenter` and `monitorexit` in `put`.
**Done when:** you know exactly which statements run inside the lock.

### Step 3.9: Disk failure injection (hypothesis)
**Guess:** `Bitcask.put` updates the keydir before `active.sync()`. If sync throws, a reader can see a value that is not durable.
**Do:** wrap `Segment` so it throws `IOException` on the Nth `force`. Call `put` and then `get`.
**Done when:** you decided what should happen and encoded it in a test.

### Step 3.10: Dead peer
**Do:** kill one node during a 3-node PUT load. `KvHandler`'s `HttpClient` has no timeouts. Take a thread dump while a request is stuck.
**Done when:** you can explain what each thread is waiting on.

**Part 3 checkpoint:** every bug has a reproducer test or a written scenario, with the root cause shown from a thread dump, stack trace or disk listing.

---

## Pitfalls
- Debugging with a breakpoint in code that is timing-sensitive. The pause changes the behavior.
- Leaving a JDWP or JMX port open on a non-local interface.
- Fixing a race without a test that fails before the fix.
- Trusting one run of a concurrency test. Repeat it many times.

## Tools to install (as you reach them)
| When | Tool |
| :--- | :--- |
| Part 1 | JDK 25, IntelliJ IDEA, `xxd` |
| Part 2 | `jcmd`, `jstack`, `jdb`, VisualVM, Eclipse MAT |
| Part 3 | `javap`, optionally `jcstress` |

## References
- JDK tools: `jcmd`, `jdb`, `jshell` (JDK 25 documentation)
- jcstress: https://github.com/openjdk/jcstress
- Related docs: `docs/bitcask-internals.md`, `docs/bitcask-roadmap.md`
