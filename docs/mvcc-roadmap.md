# Adding MVCC to ToyKV

Goal: snapshot isolation with first-committer-wins conflict detection, built on the Bitcask storage.

Design in short:
- Each commit gets a **version** from a logical counter (not wall-clock time). Versions are strictly increasing.
- A transaction reads a **snapshot**: the newest version of each key with `version <= snapshotVersion`.
- A write is buffered in the transaction and appended to the log at commit, all under one version.
- A commit aborts if another transaction committed to one of the same keys after this transaction's snapshot.
- Compaction keeps only the versions that some active snapshot can still see, plus the latest one.

Work through the tasks in order. Each task leaves the tests green. The suggested commit message follows each task.

## Tasks

- [ ] **1. Add a version to the record format**
  - Add `long version` to `Entry` and to the `RecordCodec` header: `| crc32 (4) | version (8) | keyLen (4) | valLen (4) | flags (1) | key | value |`.
  - Update `HEADER_SIZE`, the CRC range, the codec tests (including the fixed `valLen` offset in the absurd-length test) and the format docs.
  - `Bitcask.put` and `delete` write version `0` for now. Old data directories become unreadable, so delete them.
  - Commit: `Add version to record format`

- [ ] **2. Store the version in the keydir and hint file**
  - Add `version` to `KeyDirEntry` and to `HintFile.Item` (entries and the on-disk layout).
  - Compaction copies the version through to the merged segment and the hint.
  - Commit: `Carry version through keydir and hint file`

- [ ] **3. Add a logical version counter**
  - Add an `AtomicLong`-style counter in `Bitcask`. Recovery sets it to the highest version seen in the segments and hints.
  - `put` and `delete` take the next version under `writeLock` and write it to the record.
  - Test that the counter survives close and reopen.
  - Commit: `Add logical version counter`

- [ ] **4. Keep a version chain per key**
  - Change the keydir from `key -> KeyDirEntry` to `key -> list of KeyDirEntry`, newest last. A tombstone is a version too, so keep it in the chain.
  - Recovery appends to the chain in log order instead of overwriting.
  - `get`, `containsKey`, `size` and `delete` read the newest entry, so behavior stays the same. Check that `delete` still returns whether the key existed.
  - Commit: `Keep version chain per key in keydir`

- [ ] **5. Read at a snapshot version**
  - Add `Bitcask.get(key, snapshotVersion)`. It returns the newest entry with `version <= snapshotVersion`, or empty if that entry is a tombstone or none exists.
  - Test reads at older versions after overwrites and deletes.
  - Commit: `Add read at snapshot version`

- [ ] **6. Add the transaction object**
  - Add `Transaction` with a `snapshotVersion` taken from the counter at `begin()`, and a write set (`Map<String, byte[]>`, with a marker for delete).
  - `get` checks the write set first (read your own writes), then reads at the snapshot.
  - `put` and `delete` only touch the write set.
  - Add `Bitcask.begin()`. No commit yet, so tests only cover reads and the write set.
  - Commit: `Add transaction with snapshot reads`

- [ ] **7. Commit a write set atomically**
  - `commit()` takes `writeLock`, assigns one new version to all writes, appends them, then updates the keydir chains.
  - Write the batch so a crash cannot expose half of it. Either append a commit marker record after the batch, or write the batch as one record with one CRC. Pick one and document why.
  - Sync once per commit, not once per key.
  - Test that a committed transaction is visible to transactions that begin after it, and not to ones that began before.
  - Commit: `Commit transaction writes under one version`

- [ ] **8. Discard uncommitted batches on recovery**
  - During the scan, hold records of a batch until its commit marker (or complete batch record) is read. Drop an incomplete batch and truncate it like a torn record.
  - Test by truncating the log in the middle of a batch and reopening.
  - Commit: `Drop incomplete batches on recovery`

- [ ] **9. Detect write-write conflicts**
  - At commit, under `writeLock`, check each key in the write set. If the newest version in its chain is greater than `snapshotVersion`, abort with a `ConflictException`.
  - Nothing is appended when a commit aborts.
  - Test two transactions that write the same key. The first to commit wins and the second fails.
  - Commit: `Abort commit on write conflict`

- [ ] **10. Add rollback and transaction state**
  - Add `rollback()` and a state (`ACTIVE`, `COMMITTED`, `ABORTED`). Operations on a finished transaction throw.
  - Make the transaction `AutoCloseable` so an uncommitted transaction rolls back on close.
  - Commit: `Add rollback and transaction state`

- [ ] **11. Track active snapshots**
  - Keep a registry of the snapshot versions of active transactions, for example a `ConcurrentSkipListMap<Long, Integer>` of version to count.
  - Register in `begin()`, unregister on commit or rollback.
  - Expose `oldestActiveSnapshot()`, which returns the current version when nothing is active.
  - Commit: `Track active snapshot versions`

- [ ] **12. Garbage collect old versions in compaction**
  - Compaction keeps, for each key, the newest version at or below `oldestActiveSnapshot()` and every version above it. It drops the rest.
  - Drop a key whose only kept version is a tombstone at or below that snapshot.
  - Copy versions as is. Do not renumber them.
  - Test that a long-running transaction still reads its snapshot after compaction, and that old versions disappear once it ends.
  - Commit: `Drop unreachable versions during compaction`

- [ ] **13. Prune keydir chains**
  - After compaction, trim each chain to match what was kept on disk. Without this the chains grow without bound.
  - Make sure a reader that is mid-read on an old segment does not lose the file.
  - Commit: `Prune version chains after compaction`

- [ ] **14. Write isolation tests**
  - Add a test class that shows what snapshot isolation does and does not prevent:
    - no dirty reads
    - repeatable reads
    - no lost update (the conflict from task 9)
    - **write skew is allowed**. Two transactions read overlapping keys, write different keys, and both commit.
  - Commit: `Add isolation anomaly tests`

- [ ] **15. Add a concurrency stress test**
  - Run several threads doing transfers between accounts in transactions, with retry on `ConflictException`. Assert that the total balance never changes and that a read-only snapshot always sees the same total.
  - Commit: `Add concurrent transfer stress test`

- [ ] **16. Expose transactions through `Store`**
  - Add `Store.begin()` that returns a transaction working on `String` keys and values.
  - Keep `get`, `set` and `del` as auto-commit single-key operations, so `KvHandler` keeps working unchanged.
  - Commit: `Expose transactions in Store`

- [ ] **17. Add HTTP endpoints for transactions**
  - `POST /tx` returns a transaction id. `GET`, `PUT` and `DELETE` on `/kv/{key}` accept a `tx` query parameter. `POST /tx/{id}/commit` and `POST /tx/{id}/rollback` finish it. A conflict returns `409`.
  - Keep transactions in a map with an idle timeout, so an abandoned transaction does not pin old versions forever.
  - Commit: `Add transaction HTTP endpoints`

- [ ] **18. Update the README**
  - Describe the version counter, snapshot isolation, the commit protocol and the HTTP endpoints. Note that write skew is allowed.
  - Commit: `Document MVCC in README`

## Later ideas

- Serializable isolation, for example by tracking read sets and checking them at commit (a step toward serializable snapshot isolation).
- Automatic compaction triggered by garbage ratio.
- Read-only transactions that skip the commit path.
