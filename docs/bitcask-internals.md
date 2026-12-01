# Bitcask store in toykv: how it works

## 1. Architecture

```
HTTP (KvHandler) -> Store (String <-> byte[]) -> Bitcask (engine)
                                                  |- keyDir : Map<String, KeyDirEntry>   (RAM)
                                                  |- segments: Map<Integer, Segment>     (open files)
                                                  |- active : Segment                    (the one being appended to)
```

Disk layout in `data/<port>/`:

```
000001.log  000002.log  000003.log   immutable old segments + one active (highest id)
000002.hint                          optional index for a segment (written by compaction)
merge.tmp / merge.hint.tmp           compaction in progress (deleted on startup)
000004.merge                         compaction finished and committed, not yet renamed to .log
```

The model has two parts:
- **Data:** append-only log files. Records are never modified in place.
- **Index (keydir):** a map in RAM from each key to where its latest value sits on disk. A read therefore costs one hash lookup plus one disk read.

## 2. The classes

### `Entry` (record)
`record Entry(String key, byte[] value, long timestamp, boolean isDeleted)`

- A Java `record` is an immutable data carrier. The compiler generates the constructor, accessors (`entry.key()`), `equals`, `hashCode` and `toString`.
- Arrays in records compare by reference. That is fine here because `Entry` is never compared.
- `compareTo` is not used by the engine.

### `KeyDirEntry` (record)
`record KeyDirEntry(int fileId, long valueOffset, int valueSize, long timestamp)`

- It stores the **value offset**, not the record start. A read is a single positional read of `valueSize` bytes, with no header parsing.
- Compaction relies on the record's generated `equals`. `keyDir.replace(key, from, to)` only swaps if the current value equals `from`.

### `RecordCodec` (on-disk format)
```
| crc32(4) | timestamp(8) | keyLen(4) | valLen(4) | flags(1) | key | value |
```
`HEADER_SIZE = 21`. Integers are big-endian, which is the `ByteBuffer` default.

Encoding:
1. `ByteBuffer.allocate(...)` creates one buffer for the whole record.
2. `buf.position(CRC_SIZE)` skips the first 4 bytes, then the header fields, key and value are put in.
3. `CRC32` (`java.util.zip`) runs over everything after the CRC field.
4. `buf.putInt(0, crc)` is an absolute put. It fills the CRC slot without moving the position.
5. A tombstone sets flag bit 0 and has an empty value.

Decoding, `decode(FileChannel, offset)`, returns `Optional<Decoded>`:
1. If the file has fewer than 21 bytes left, it returns empty.
2. It reads the header with a positional read and `readFully`. `channel.read(buf, position)` can return fewer bytes than requested, so the loop continues until the buffer is full. A return of `-1` means EOF.
3. It validates `keyLen` and `valLen` against the remaining file size **before allocating**. A corrupt header therefore cannot cause a huge allocation or an `OutOfMemoryError`. `(long) keyLen + valLen` is cast to avoid `int` overflow.
4. It recomputes the CRC and compares it with the stored one. A mismatch returns empty.
5. It returns `Decoded(entry, valueOffset, nextOffset)`, so a scanner can walk the file record by record.

Empty means "stop reading here". It covers a clean EOF, a torn write and corruption.

### `Segment` (one log file)
- Wraps a `FileChannel`.
- A writable segment opens with `CREATE, READ, WRITE`. A read-only segment opens with `READ`. `APPEND` can't be combined with `READ` in NIO, so the segment tracks `size` itself and writes at an explicit offset.
- **Positional I/O:** `channel.write(buf, pos)` and `channel.read(buf, pos)` take an absolute position. They don't touch the channel's shared cursor, so many threads can read at once without locking.
- `append` is `synchronized`. It records `offset = size`, writes in a loop (a write can be partial) and then sets `size`.
- `size` is `volatile`, so reader threads see the latest value.
- `path` is `volatile` because `moveTo` can change it.
- `sync()` calls `channel.force(false)`, which is like `fdatasync`. It flushes data but not all metadata, which is enough for appended data.
- `truncate(newSize)` cuts a torn tail.
- `moveTo` uses `Files.move(..., ATOMIC_MOVE)`. The open channel stays valid after a rename on POSIX, because the file descriptor refers to the inode.
- `implements AutoCloseable` allows try-with-resources and `close()`.

### `HintFile`
A compact index of one segment (key, offset, size, timestamp, no values), so startup can skip reading the big data file.
```
entries: | timestamp(8) | valueSize(4) | valueOffset(8) | keyLen(4) | key | ...
footer:  | entryCount(4) | dataSize(8) | crc32(4) |
```
- Writing: `CheckedOutputStream` wraps a `BufferedOutputStream` and computes the CRC while writing. `DataOutputStream` writes the primitives. The CRC itself is written through a second `DataOutputStream` on the unchecked `buffered` stream, so it isn't included in its own checksum. `channel.force(true)` then makes it durable.
- Reading: it loads the whole file with `Files.readAllBytes`, wraps it in a `ByteBuffer`, and checks the CRC and the `dataSize` against the segment's current size. It also checks every length for sanity. Any problem returns `Optional.empty()`, and the caller falls back to scanning the data file. A hint is only a cache, never a source of truth.

### `Store`
A thin adapter. It converts `String` to and from UTF-8 `byte[]` and maps `Optional<byte[]>` to `Optional<String>`. Its methods are `get`, `set` and `del`.

## 3. `Bitcask` state and concurrency primitives

| Field | Type | Purpose |
|---|---|---|
| `keyDir` | `ConcurrentHashMap<String,KeyDirEntry>` | Lock-free reads, atomic `replace`. |
| `segments` | `ConcurrentHashMap<Integer,Segment>` | Readers look up segments without a lock. |
| `writeLock` | `Object` used with `synchronized` | Serializes `put`, `delete`, `close`, and the start and end of compaction. |
| `compactionLock` | `ReentrantLock` | Allows only one compaction at a time. |
| `active` | `Segment` | Only touched under `writeLock`. |
| `closed` | `boolean` | Guarded by `writeLock`. |
| `closing` | `volatile boolean` | Set outside the lock so a compaction running without the lock notices and stops. |

The design is **single writer, many lock-free readers**.

## 4. Flows

### 4.1 Startup (constructor)
```
createDirectories
finishInterruptedCompaction()
removeOrphanedHints()
active = recover()
```
If any step fails, `closeQuietly()` closes opened files and the exception is rethrown. Without this, file handles would leak.

**a) `finishInterruptedCompaction`**
- Deletes `merge.tmp` and `merge.hint.tmp`. These are incomplete.
- For each `NNNNNN.merge` file (fully written and synced), it deletes every segment and hint with a lower id, since those were its inputs. It then renames the merge file to `.log`.
- The rename of `.tmp` to `.merge` was the commit point. The crash cases are:
  - Before the commit: the old segments are intact and the tmp is thrown away.
  - After the commit: the merge file is complete and startup finishes the job.

**b) `removeOrphanedHints`** deletes `.hint` files with no matching `.log`.

**c) `recover`**
- `listSegmentIds` lists the directory with `Files.list` (a `Stream` that must be closed, hence try-with-resources). It matches names with a regex `Pattern` and sorts them numerically.
- If there are no segments, it creates `000001.log`.
- Otherwise it processes segments in ascending id order. This matters because later records override earlier ones.
  - The **last** segment opens writable and is always scanned fully, since it may end in a torn record.
  - Older segments open read-only. If a valid hint exists, `loadHint` is used and the data file is not read. If not, `scan` is used.

**`scan(segment)`**
- Starting at offset 0, it loops `readRecord(offset)` until it gets empty.
- For each record, it applies it only if the keydir has no entry for the key, or the existing entry's timestamp is `<=` the record's timestamp. Equal timestamps go to the later record.
- A tombstone removes the key. Otherwise it puts a new `KeyDirEntry`.
- After the loop, if `offset < segment.size()`, the tail is unreadable:
  - For the last segment, it truncates to `offset`, so new appends don't land after garbage.
  - For older segments, it only logs.

### 4.2 `put(key, value)`
```java
byte[] record = RecordCodec.encode(...)      // outside the lock (CPU work)
synchronized (writeLock) {
    ensureOpen();
    rollIfNeeded(record.length);
    long recordOffset = active.append(record);
    long valueOffset  = recordOffset + HEADER_SIZE + keyBytes.length;
    keyDir.put(key, new KeyDirEntry(active.fileId(), valueOffset, value.length, ts));
    active.sync();                           // fdatasync before returning
}
```
- Encoding and the timestamp happen before the lock, to keep the critical section short.
- `rollIfNeeded`: if the active segment is non-empty and `size + record > maxSegmentBytes`, it syncs the old segment and opens `fileId + 1` via `openSegment`, which registers it in `segments`. The old segment stays open so reads of its keys keep working. The `size > 0` check means a record bigger than the limit still goes into an empty segment instead of rolling forever.
- The value offset is computed from the record offset, because the codec layout is fixed.
- Every write is synced. This is the safest policy and the slowest.
- The keydir is updated before `sync()`. A concurrent reader could see a value that is not yet durable until `sync()` returns. That is a small inconsistency to be aware of.

### 4.3 `get(key)` (lock-free)
1. `keyDir.get(key)`. If the result is null, it returns `Optional.empty()`.
2. `segments.get(loc.fileId())` returns the segment, and `segment.read(valueOffset, valueSize)` does one positional read.
3. **Race with compaction:** the segment may be closed or removed between steps 1 and 2. That raises `ClosedChannelException`, or `segment == null` is turned into one by the code. The catch block re-reads the keydir:
   - If the key is gone, it returns empty.
   - If the entry is unchanged (`equals`, which uses record semantics), the failure is genuine, so it throws `IOException`.
   - If the entry changed, it retries at the new location in the `while (true)` loop.

This is optimistic concurrency. Readers take no lock and retry on the rare conflict.

### 4.4 `delete(key)`
Under `writeLock`:
1. If the key is not in the keydir, it returns `false` and writes nothing.
2. Otherwise it encodes a **tombstone** (flag bit set, empty value), rolls if needed, appends, removes the key from the keydir and syncs.

Because files are append-only, a delete must itself be a record. Otherwise recovery would resurrect the old value.

### 4.5 `close()`
- It sets `closing = true` first, outside the lock, so a running compaction aborts.
- Inside the lock it is idempotent via `closed`. It syncs the active segment and closes all segments. It collects the first `IOException` as the failure and adds later ones with `addSuppressed`, so none are lost.
- `App` registers a JVM shutdown hook that stops the HTTP server and then calls `store.close()`.

### 4.6 Compaction (`compact()`)
Compaction removes overwritten values, deleted keys and tombstones. It has three phases so that reads and writes aren't blocked for the whole copy.

**Phase 1, under `writeLock` (short):**
- `inputs` are all segments with `id <= oldActive.id`, sorted by id.
- If their total size is 0, it returns 0.
- `mergeId = oldActive.id + 1`, and the output goes to `merge.tmp`.
- A new active segment `oldActive.id + 2` is opened. Ids therefore still sort in write order. The merged data sits after the old data and before all new writes, and it never collides with an input id.
- Inputs are now frozen because nobody appends to them.

**Phase 2, no lock:** `copyLiveRecords`
- For each input record, it skips tombstones. It also skips records the keydir doesn't point at exactly, which means the same `fileId` and `valueOffset`. Those are stale. It appends live records to `merged` and builds a `Relocation(key, from, to)` list.
- It checks `closing` each iteration so shutdown can interrupt it.
- It then syncs the merged file and writes the hint file. `writeHint` writes to `merge.hint.tmp` and then does an atomic move. If it fails, only a warning is logged, since the hint is optional.

**Phase 3, under `writeLock`:**
- If the store was closed, it returns 0.
- `merged.moveTo("NNNNNN.merge")` is the **commit point**. Then `syncDir` fsyncs the directory so the rename is durable. It opens the directory as a `FileChannel` and calls `force(true)`, which works on Linux but is best-effort elsewhere.
- `install`:
  - It registers the merged segment.
  - For each relocation, it calls `keyDir.replace(key, from, to)`, an atomic compare-and-swap. A key that was overwritten or deleted during phase 2 no longer equals `from`, so the newer value is **not** clobbered. The stale copy left in the merge file is harmless, because a newer record lives in a later segment, and recovery's timestamp rule handles it.
  - It removes the old segments from the map, closes and deletes them and their hints. Readers holding an old location hit `ClosedChannelException` and retry via the keydir (see 4.3).
  - It renames `.merge` to `.log`. If that fails, startup finishes it later.
- The `finally` block cleans up the tmp and hint files if the compaction never committed (`committed` flag).

Crash cases:

| Crash point | Result at next startup |
|---|---|
| During copy | `merge.tmp` is deleted. Old segments are intact. |
| After the `.merge` rename | The leftover `.merge` is finished (inputs deleted, renamed to `.log`). |
| After the rename to `.log` | Normal state. |

## 5. Java concepts used

- **`java.nio.channels.FileChannel`:** positional `read` and `write` (thread-safe, no shared cursor), `force` (fsync), `truncate`, `size`.
- **`ByteBuffer`:** `allocate`, `wrap`, `flip`, `position`, relative and absolute get and put, and big-endian byte order by default.
- **`java.util.zip.CRC32` and `CheckedOutputStream`:** checksums for corruption detection.
- **Records:** immutable value types with structural equality (`KeyDirEntry`, `Entry`, `Decoded`, `Item`, `Relocation`). The equality is the basis of the keydir CAS.
- **`Optional`:** a typed "no result", used for end of file, corrupt records and missing hints.
- **`ConcurrentHashMap`:** lock-free reads, and atomic `replace(key, old, new)`.
- **`synchronized` and `ReentrantLock`:** a monitor for writes, and an explicit lock for exclusive compaction. The lock is released in `finally`.
- **`volatile`:** visibility of `size`, `path` and `closing` across threads without locking.
- **`AutoCloseable` and try-with-resources:** for channels and `Files.list` streams.
- **`java.nio.file.Files` and `StandardCopyOption.ATOMIC_MOVE`:** atomic renames that underpin crash safety.
- **Regex `Pattern`/`Matcher`:** parsing file names like `000001.log`.
- **Streams:** `inputs` is filtered, sorted and collected with `.toList()`.
- **Exception handling:** `IOException | RuntimeException` multi-catch, `addSuppressed`, and best-effort `catch (IOException ignored)` for cleanup.
- **Virtual threads:** `App` uses `Executors.newVirtualThreadPerTaskExecutor()`, so each HTTP request runs on a virtual thread. Positional reads and the short `synchronized` sections suit that model. In older JDKs, `synchronized` blocks that do blocking I/O (such as `sync()` here) can pin the carrier thread.

## 6. Guarantees and limits

- Durability: every `put` and `delete` is `fdatasync`ed before it returns.
- Torn tail: the CRC plus truncation on startup make a crash mid-write safe.
- The whole keyspace must fit in RAM.
- Writes are fully serialized, and each one pays an fsync.
- Read-after-write is consistent through the keydir.
- A key and value are stored as UTF-8 strings at the HTTP layer. Values are read fully into memory, so there is no streaming.
- `KvHandler` replicates writes to peers synchronously and best-effort. This is separate from the storage engine.
