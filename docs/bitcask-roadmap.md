I'll read your existing code first so the guide fits it.# Building Bitcask in ToyKV

Your `Store` is an in-memory `ConcurrentHashMap`, and `KvHandler` only calls `get`, `set` and `del`. You can swap the storage underneath without touching the HTTP layer.

## How Bitcask works

- Data lives in append-only **segment files**. Only one file, the *active* file, is written to. Older files are immutable.
- An in-memory **keydir** maps each key to `(fileId, valueOffset, valueSize, timestamp)`.
- A write appends a record to the active file and updates the keydir.
- A read looks up the keydir and does one disk seek to read the value.
- A delete appends a **tombstone** record and removes the key from the keydir.
- On startup, you scan all segment files in order to rebuild the keydir.
- **Compaction** (merge) rewrites the live records from old segments into new ones and deletes the old files.

## Step 1: Define the on-disk record format

Use a fixed header followed by the key and value bytes:

```
| crc32 (4) | timestamp (8) | keyLen (4) | valLen (4) | flags (1) | key | value |
```

- `crc32` covers everything after it. It lets you detect a torn write at the end of a file after a crash.
- `flags` has a tombstone bit. Alternatively, use `valLen = -1` for a tombstone.
- Your existing `Entry(key, byte[] value, long timestamp, boolean isDeleted)` already matches this record. Reuse it.

## Step 2: Write a record codec

Create `storage/RecordCodec.java` with two methods:

- `byte[] encode(Entry e)` builds the record with `ByteBuffer` and computes the CRC with `java.util.zip.CRC32`.
- `Entry decode(FileChannel ch, long offset)` returns the entry plus the offset of the next record. It returns "end/corrupt" when the header is truncated or the CRC doesn't match.

Unit-test the round-trip before going further.

## Step 3: Add the keydir type

```java
record KeyDirEntry(int fileId, long valueOffset, int valueSize, long timestamp) {}
```

Keep `Map<String, KeyDirEntry> keyDir = new ConcurrentHashMap<>()`.

Store the **value offset**, not the record offset, so a read is one `pread` of `valueSize` bytes with no header parsing.

## Step 4: Implement a segment

Create `storage/Segment.java`. Each segment wraps one file, named like `data/000001.log`, and holds:

- a `FileChannel` opened with `READ` (and `WRITE`, `APPEND` for the active segment)
- `append(byte[] record)`, which returns the offset where it was written
- `read(long offset, int size)`, which uses `channel.read(ByteBuffer, position)`. A positional read is thread-safe and doesn't move a shared cursor.
- `size()`, `sync()` (calls `channel.force(false)`) and `close()`

## Step 5: Implement the `Bitcask` class

This is the core of the work. Create `storage/Bitcask.java`.

State:
- `Path dir`
- `Map<Integer, Segment> segments`
- `Segment active`
- `keyDir`
- a `ReentrantReadWriteLock`, or just `synchronized` on writes (reads are lock-free via the `ConcurrentHashMap`)
- `maxSegmentBytes` (for example 64 MB)

Operations:
- **`put(key, value)`**
  1. Take the write lock.
  2. Encode the record.
  3. If `active.size() + record.length > maxSegmentBytes`, roll to a new segment (`fileId + 1`).
  4. Append, then update the keydir with the value offset.
  5. Optionally `sync()` according to your durability policy (see Step 8).
- **`get(key)`**
  1. Look up the keydir. If it's missing, return empty.
  2. Read `valueSize` bytes from `segments.get(fileId)` at `valueOffset`.
- **`delete(key)`**
  1. If the key isn't in the keydir, return false.
  2. Otherwise append a tombstone and remove the key from the keydir.

## Step 6: Recover on startup

In the constructor:

1. List `*.log` files in `dir` and sort them by id.
2. For each file, scan records from offset 0:
   - If the record is a tombstone, `keyDir.remove(key)`.
   - Otherwise, `keyDir.put(key, new KeyDirEntry(...))`. Apply it only if the record's timestamp is at least the existing one.
3. If a record fails its CRC or is truncated, stop reading that file. If it's the last file, **truncate it to the last good offset** so new appends don't land after garbage.
4. Open the highest-numbered segment as the active one. If there are no files, create `000001.log`.

## Step 7: Wire it into the existing code

- Make `Store` delegate to `Bitcask`: `get` converts `Optional<byte[]>` to `Optional<String>` (UTF-8), `set` and `del` pass through.
- Take a data directory in `Store`'s constructor. Your cluster has three nodes on one machine, so use a per-node directory such as `data/8080`. Pass it from `App` using the port.
- Add a shutdown hook in `App` that calls `store.close()`.
- **TTL decision:** your current `Store` expires keys after 30 seconds, which conflicts with a persistent store. Choose one of these:
  - Drop TTL.
  - Add an `expiresAt` field to the record format and check it on read. Expired entries are then dropped during compaction.

## Step 8: Choose a durability policy

- **Sync every write** (`force(false)` after each append): safest and slowest.
- **Sync on an interval** (for example every 1 second from a scheduled task): this is the usual compromise.
- **Never sync** (rely on the OS): fastest, but you can lose recent writes on power loss.

Make it a constructor option.

## Step 9: Implement compaction

Run it from a background thread or on demand:

1. Pick the immutable segments, which means every segment except the active one.
2. Create a new merge segment. For each record in the old segments, keep it only if the keydir still points at *that exact* `(fileId, offset)`. That check means the record is the live version.
3. Append the live records to the merge segment and update the keydir to point to the new location. Do this under the write lock, or use `keyDir.replace(key, old, new)` so a concurrent `put` isn't overwritten.
4. Delete the old segment files and remove them from `segments`.
5. Tombstones for keys that no longer exist in any older segment can be dropped. The simple approach is to drop them whenever you compact all immutable segments.

For crash safety, write the merge output under a temporary name and rename it into place only after it is fully written and synced. Delete leftover temp files on startup.

## Step 10: Add optional hint files

During compaction, write a `.hint` file next to each merged segment. It holds `(key, valueOffset, valueSize, timestamp)` for each record, without the values. At startup, load the hint file instead of scanning the whole data file. Skip this until the basic version works.

## Step 11: Test

Cover these cases:

- The round-trip of the codec.
- A put/get/delete/overwrite sequence.
- Restart persistence: write, close, reopen, read.
- Segment rollover with a tiny `maxSegmentBytes`.
- A torn write: append garbage or truncate the last record, reopen, and check that the earlier data survives.
- Compaction: after compacting, all live data is intact and the disk size shrinks.
- Concurrent puts and gets from multiple threads.

## Suggested order

1. Codec
2. Segment
3. `Bitcask` with put/get and no rollover
4. Recovery
5. Rollover
6. Delete and tombstones
7. Wire into `Store` and `App`
8. Compaction
9. Hint files

You'll have a working persistent store after step 7.

## Known limits

- The whole keyspace must fit in memory.
- Your command parser splits on spaces, so values can't contain spaces. That's a separate problem from storage.
- `exchange.sendResponseHeaders(200, response.length())` uses the character count, not the byte count. This will break for non-ASCII values.

I can implement any of these steps in the repo, starting with the codec and segment, if you'd like.