package io.github.ashez2000.toykv.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Bitcask-style key/value store: append-only segment files plus an in-memory keydir.
 *
 * <p>Writes ({@link #put}, {@link #delete}) are serialized by a lock. Reads ({@link #get}) take no
 * lock: they look up the keydir and do one positional read on the segment it points to.
 *
 * <p>On startup the constructor replays all segments to rebuild the keydir. A torn record at the
 * end of the last segment is truncated away.
 *
 * <p>Every write is forced to disk before {@link #put} or {@link #delete} returns.
 *
 * <p>{@link #compact()} rewrites the live records of all existing segments into one new segment and
 * deletes the old files. Reads and writes continue while it copies data. It also writes a hint
 * file ({@code NNNNNN.hint}) for the new segment so startup can skip reading that segment's data.
 */
public final class Bitcask implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(Bitcask.class);

    public static final long DEFAULT_MAX_SEGMENT_BYTES = 64L * 1024 * 1024;

    private static final Pattern SEGMENT_NAME = Pattern.compile("(\\d{1,9})\\.log");
    /** A finished compaction output that has not yet replaced the old segments. */
    private static final Pattern MERGE_NAME = Pattern.compile("(\\d{1,9})\\.merge");
    /** A compaction output still being written; discarded on startup. */
    private static final String MERGE_TMP = "merge.tmp";
    private static final String HINT_TMP = "merge.hint.tmp";
    private static final Pattern HINT_NAME = Pattern.compile("(\\d{1,9})\\.hint");

    private final Path dir;
    private final long maxSegmentBytes;
    private final Map<Integer, Segment> segments = new ConcurrentHashMap<>();
    private final Map<String, KeyDirEntry> keyDir = new ConcurrentHashMap<>();
    private final Object writeLock = new Object();

    private final ReentrantLock compactionLock = new ReentrantLock(); // one compaction at a time

    private Segment active; // guarded by writeLock for writes; reads use the segments map
    private boolean closed; // guarded by writeLock
    private volatile boolean closing; // set at the start of close() so a running compaction stops early

    public Bitcask(Path dir) throws IOException {
        this(dir, DEFAULT_MAX_SEGMENT_BYTES);
    }

    public Bitcask(Path dir, long maxSegmentBytes) throws IOException {
        if (maxSegmentBytes <= 0) {
            throw new IllegalArgumentException("maxSegmentBytes must be positive");
        }
        this.dir = dir;
        this.maxSegmentBytes = maxSegmentBytes;

        log.info("Opening store dir={} maxSegmentBytes={}", dir, maxSegmentBytes);
        long startNanos = System.nanoTime();
        Files.createDirectories(dir);
        try {
            finishInterruptedCompaction();
            removeOrphanedHints();
            this.active = recover();
        } catch (IOException | RuntimeException e) {
            log.error("Failed to open store dir={}, releasing opened segments", dir, e);
            closeQuietly();
            throw e;
        }
        log.info("Store opened dir={} segments={} keys={} activeSegment={} activeBytes={} tookMs={}",
                dir, segments.size(), keyDir.size(), active.fileId(), active.size(),
                (System.nanoTime() - startNanos) / 1_000_000);
    }

    /**
     * Rebuilds the keydir by scanning every segment in id order, then returns the segment to
     * append to (the highest id, or a new {@code 000001.log} for an empty directory).
     */
    private Segment recover() throws IOException {
        List<Integer> ids = listSegmentIds();
        if (ids.isEmpty()) {
            log.info("No segments found in {}, creating the first one", dir);
            return openSegment(1);
        }

        log.info("Recovering {} segment(s): {}", ids.size(), ids);
        int lastId = ids.get(ids.size() - 1);
        for (int id : ids) {
            boolean isLast = id == lastId;
            Segment segment = Segment.open(dir, id, isLast);
            segments.put(id, segment);
            // The last segment is always scanned: it may end in a torn record that needs truncating.
            // Older segments can use their hint file when it is valid, which skips reading the data file.
            if (isLast || !loadHint(segment)) {
                log.debug("Scanning segment {} ({} bytes, last={})", id, segment.size(), isLast);
                scan(segment, isLast);
            } else {
                log.debug("Segment {} loaded from hint file", id);
            }
        }
        return segments.get(lastId);
    }

    /** Fills the keydir from the segment's hint file. Returns false if there is no usable hint. */
    private boolean loadHint(Segment segment) {
        Optional<List<HintFile.Item>> items = HintFile.read(
                dir.resolve(HintFile.fileName(segment.fileId())), segment.size());
        if (items.isEmpty()) {
            log.debug("No usable hint for segment {}, falling back to a data scan", segment.fileId());
            return false;
        }
        log.debug("Loading {} key(s) from hint of segment {}", items.get().size(), segment.fileId());
        for (HintFile.Item item : items.get()) {
            KeyDirEntry existing = keyDir.get(item.key());
            // Same rule as scan(): keep the keydir's entry if it is newer.
            if (existing == null || existing.timestamp() <= item.timestamp()) {
                keyDir.put(item.key(), new KeyDirEntry(
                        segment.fileId(), item.valueOffset(), item.valueSize(), item.timestamp()));
            }
        }
        return true;
    }

    /** Replays one segment into the keydir. */
    private void scan(Segment segment, boolean isLast) throws IOException {
        long offset = 0;
        long records = 0;
        while (true) {
            Optional<RecordCodec.Decoded> next = segment.readRecord(offset);
            if (next.isEmpty()) {
                break;
            }
            records++;
            RecordCodec.Decoded record = next.get();
            Entry entry = record.entry();
            KeyDirEntry existing = keyDir.get(entry.key());
            // Apply a record unless the keydir already holds a newer one for the key.
            if (existing == null || existing.timestamp() <= entry.timestamp()) {
                if (entry.isDeleted()) {
                    keyDir.remove(entry.key());
                } else {
                    keyDir.put(entry.key(), new KeyDirEntry(
                            segment.fileId(), record.valueOffset(), entry.value().length, entry.timestamp()));
                }
            }
            offset = record.nextOffset();
        }
        log.debug("Scanned segment {}: {} record(s), valid up to offset {} of {}",
                segment.fileId(), records, offset, segment.size());

        if (offset < segment.size()) {
            long bad = segment.size() - offset;
            if (isLast) {
                // Torn write from a crash: cut it off so new appends don't land after garbage.
                log.warn("Recovery: truncating {} unreadable bytes at offset {} of {}", bad, offset, segment.path());
                segment.truncate(offset);
            } else {
                log.warn("Recovery: ignoring {} unreadable bytes at offset {} of {}", bad, offset, segment.path());
            }
        }
    }

    /** Ids of the {@code NNNNNN.log} files in the data directory, ascending. */
    private List<Integer> listSegmentIds() throws IOException {
        List<Integer> ids = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            files.forEach(p -> {
                Matcher m = SEGMENT_NAME.matcher(p.getFileName().toString());
                if (m.matches()) {
                    ids.add(Integer.parseInt(m.group(1)));
                }
            });
        }
        Collections.sort(ids);
        return ids;
    }

    private void closeQuietly() {
        for (Segment s : segments.values()) {
            try {
                s.close();
            } catch (IOException e) {
                // already failing; nothing useful to do
                log.debug("Ignoring failure while closing segment {} after startup error", s.fileId(), e);
            }
        }
    }

    /** Stores {@code value} under {@code key}, replacing any previous value. */
    public void put(String key, byte[] value) throws IOException {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
        long timestamp = System.currentTimeMillis();
        byte[] record = RecordCodec.encode(new Entry(key, value, timestamp, false));

        synchronized (writeLock) {
            ensureOpen();
            rollIfNeeded(record.length);
            long recordOffset = active.append(record);
            long valueOffset = recordOffset + RecordCodec.HEADER_SIZE + keyBytes.length;
            keyDir.put(key, new KeyDirEntry(active.fileId(), valueOffset, value.length, timestamp));
            active.sync();
            log.debug("put key={} segment={} valueOffset={} valueSize={}",
                    key, active.fileId(), valueOffset, value.length);
        }
    }

    /** Returns the current value for {@code key}, or empty if it is absent or deleted. */
    public Optional<byte[]> get(String key) throws IOException {
        Objects.requireNonNull(key, "key");
        KeyDirEntry loc = keyDir.get(key);
        if (loc == null) {
            log.debug("get key={} miss", key);
            return Optional.empty();
        }
        while (true) {
            Segment segment = segments.get(loc.fileId());
            try {
                if (segment == null) {
                    throw new ClosedChannelException();
                }
                byte[] value = segment.read(loc.valueOffset(), loc.valueSize());
                log.debug("get key={} hit segment={} valueOffset={} valueSize={}",
                        key, loc.fileId(), loc.valueOffset(), loc.valueSize());
                return Optional.of(value);
            } catch (ClosedChannelException e) {
                // A compaction may have moved this key and closed its old segment between our keydir
                // lookup and the read. If the keydir entry changed, read from the new location.
                KeyDirEntry current = keyDir.get(key);
                if (current == null) {
                    log.debug("get key={} deleted while reading segment {}", key, loc.fileId());
                    return Optional.empty();
                }
                if (current.equals(loc)) {
                    log.error("get key={} failed: segment {} is unavailable and the keydir is unchanged",
                            key, loc.fileId(), e);
                    throw new IOException("segment " + loc.fileId() + " is unavailable for key " + key, e);
                }
                log.debug("get key={} retrying: moved from segment {} to {}", key, loc.fileId(), current.fileId());
                loc = current;
            } catch (IOException e) {
                log.error("get key={} failed reading segment={} offset={} size={}",
                        key, loc.fileId(), loc.valueOffset(), loc.valueSize(), e);
                throw e;
            }
        }
    }

    /**
     * Deletes {@code key} by appending a tombstone.
     *
     * @return true if the key existed
     */
    public boolean delete(String key) throws IOException {
        Objects.requireNonNull(key, "key");
        synchronized (writeLock) {
            ensureOpen();
            if (!keyDir.containsKey(key)) {
                log.debug("delete key={} ignored: key not found", key);
                return false;
            }
            byte[] record = RecordCodec.encode(new Entry(key, new byte[0], System.currentTimeMillis(), true));
            rollIfNeeded(record.length);
            active.append(record);
            keyDir.remove(key);
            active.sync();
            log.debug("delete key={} wrote tombstone to segment={}", key, active.fileId());
            return true;
        }
    }

    public boolean containsKey(String key) {
        return keyDir.containsKey(key);
    }

    public int size() {
        return keyDir.size();
    }

    @Override
    public void close() throws IOException {
        closing = true;
        synchronized (writeLock) {
            if (closed) {
                log.debug("close() called on an already closed store");
                return;
            }
            log.info("Closing store dir={} segments={} keys={}", dir, segments.size(), keyDir.size());
            closed = true;
            IOException failure = null;
            try {
                active.sync();
            } catch (IOException e) {
                log.error("Failed to sync active segment {} on close", active.fileId(), e);
                failure = e;
            }
            for (Segment s : segments.values()) {
                try {
                    s.close();
                } catch (IOException e) {
                    log.error("Failed to close segment {}", s.fileId(), e);
                    if (failure == null) {
                        failure = e;
                    } else {
                        failure.addSuppressed(e);
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
            log.info("Store closed dir={}", dir);
        }
    }

    /**
     * Compacts the store: copies the live records of every existing segment into one new segment
     * and deletes the old files, dropping overwritten values, deleted keys and tombstones.
     *
     * <p>Writes made while it runs go to a new active segment and are left untouched. Reads and
     * writes are only blocked briefly at the start and at the end.
     *
     * <p>Crash safety: the output is written to {@code merge.tmp} and synced, then renamed to
     * {@code NNNNNN.merge}. That rename is the commit point. On startup, a leftover
     * {@code merge.tmp} is deleted, and a {@code .merge} file is finished by deleting the segments
     * it replaces and renaming it to {@code .log}.
     *
     * @return the number of bytes reclaimed; 0 if there was nothing to compact or the store was closed
     */
    public long compact() throws IOException {
        log.debug("Compaction requested, waiting for the compaction lock");
        compactionLock.lock();
        try {
            long startNanos = System.nanoTime();
            long reclaimed = runCompaction();
            log.info("Compaction finished reclaimedBytes={} tookMs={}",
                    reclaimed, (System.nanoTime() - startNanos) / 1_000_000);
            return reclaimed;
        } catch (IOException | RuntimeException e) {
            log.error("Compaction failed", e);
            throw e;
        } finally {
            compactionLock.unlock();
        }
    }

    private record Relocation(String key, KeyDirEntry from, KeyDirEntry to) {
    }

    private long runCompaction() throws IOException {
        List<Segment> inputs;
        long inputBytes;
        int mergeId;
        Segment merged;

        // Phase 1 (write lock): freeze the current segments by starting a fresh active segment.
        // The output gets the id between the old active segment and the new one, so ids still
        // sort in write order and the output never collides with an input's id.
        synchronized (writeLock) {
            ensureOpen();
            Segment oldActive = active;
            inputs = segments.values().stream()
                    .filter(s -> s.fileId() <= oldActive.fileId())
                    .sorted(Comparator.comparingInt(Segment::fileId))
                    .toList();
            inputBytes = inputs.stream().mapToLong(Segment::size).sum();
            if (inputBytes == 0) {
                log.info("Compaction skipped: nothing to compact");
                return 0;
            }
            mergeId = oldActive.fileId() + 1;
            log.info("Compaction started inputSegments={} inputBytes={} mergeId={} newActiveSegment={}",
                    inputs.size(), inputBytes, mergeId, oldActive.fileId() + 2);
            Path tmp = dir.resolve(MERGE_TMP);
            Files.deleteIfExists(tmp);
            merged = Segment.openFile(tmp, mergeId, true);
            try {
                active = openSegment(oldActive.fileId() + 2);
            } catch (IOException | RuntimeException e) {
                discard(merged);
                throw e;
            }
        }

        boolean committed = false;
        try {
            // Phase 2 (no lock): copy live records. The inputs are immutable, so this is safe.
            List<Relocation> moved = copyLiveRecords(inputs, merged, mergeId);
            merged.sync();
            log.debug("Compaction copied {} live record(s), mergedBytes={}", moved.size(), merged.size());
            writeHint(mergeId, moved, merged.size());

            // Phase 3 (write lock): commit, repoint the keydir, drop the old segments.
            synchronized (writeLock) {
                if (closed) {
                    log.info("Compaction abandoned: store was closed before commit");
                    return 0;
                }
                merged.moveTo(dir.resolve(mergeFileName(mergeId))); // commit point
                committed = true;
                log.debug("Compaction committed as {}", mergeFileName(mergeId));
                syncDir(dir);
                install(inputs, merged, mergeId, moved);
                return inputBytes - merged.size();
            }
        } catch (IOException e) {
            if (closing) {
                log.info("Compaction aborted because the store is closing: {}", e.getMessage());
                return 0; // close() closed the files under us; nothing was committed
            }
            throw e;
        } finally {
            if (!committed) {
                log.debug("Compaction did not commit, discarding temporary files for mergeId={}", mergeId);
                discard(merged);
                deleteQuietly(dir.resolve(HintFile.fileName(mergeId)));
            }
        }
    }

    /**
     * Writes the hint file for the merge output. The hint is only an optimization, so a failure is
     * logged and the compaction continues without it.
     */
    private void writeHint(int mergeId, List<Relocation> moved, long dataSize) {
        Path tmp = dir.resolve(HINT_TMP);
        try {
            List<HintFile.Item> items = new ArrayList<>(moved.size());
            for (Relocation r : moved) {
                items.add(new HintFile.Item(r.key(), r.to().valueOffset(), r.to().valueSize(), r.to().timestamp()));
            }
            HintFile.write(tmp, items, dataSize);
            Files.move(tmp, dir.resolve(HintFile.fileName(mergeId)), StandardCopyOption.ATOMIC_MOVE);
            log.debug("Wrote hint file {} with {} item(s)", HintFile.fileName(mergeId), items.size());
        } catch (IOException e) {
            log.warn("Compaction: could not write hint file for segment {}, startup will scan the data file instead",
                    mergeId, e);
            deleteQuietly(tmp);
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            // best effort; leftovers are cleaned up on startup
            log.debug("Could not delete {}, it will be cleaned up on startup", path, e);
        }
    }

    /** Appends every record that the keydir still points at to {@code merged}. */
    private List<Relocation> copyLiveRecords(List<Segment> inputs, Segment merged, int mergeId) throws IOException {
        List<Relocation> moved = new ArrayList<>();
        for (Segment input : inputs) {
            long offset = 0;
            while (true) {
                if (closing) {
                    throw new IOException("store is closing");
                }
                Optional<RecordCodec.Decoded> next = input.readRecord(offset);
                if (next.isEmpty()) {
                    break;
                }
                RecordCodec.Decoded record = next.get();
                offset = record.nextOffset();
                Entry entry = record.entry();
                if (entry.isDeleted()) {
                    continue;
                }

                // Live only if the keydir points at this exact record.
                KeyDirEntry current = keyDir.get(entry.key());
                if (current == null || current.fileId() != input.fileId()
                        || current.valueOffset() != record.valueOffset()) {
                    continue;
                }

                int keyLength = entry.key().getBytes(StandardCharsets.UTF_8).length;
                long recordOffset = merged.append(RecordCodec.encode(entry));
                long valueOffset = recordOffset + RecordCodec.HEADER_SIZE + keyLength;
                moved.add(new Relocation(entry.key(), current,
                        new KeyDirEntry(mergeId, valueOffset, entry.value().length, entry.timestamp())));
            }
        }
        return moved;
    }

    /**
     * Switches the store over to the committed merge file. Runs under the write lock after the
     * commit point, so failures are logged and left for the next startup to finish.
     */
    private void install(List<Segment> inputs, Segment merged, int mergeId, List<Relocation> moved) {
        segments.put(mergeId, merged);

        // Only repoint keys that were not overwritten or deleted while we were copying.
        // A stale copy left in the merge file is harmless: the newer record sits in a later segment.
        for (Relocation r : moved) {
            keyDir.replace(r.key(), r.from(), r.to());
        }

        // Readers holding an old location retry via the keydir (see get()).
        for (Segment input : inputs) {
            segments.remove(input.fileId());
            try {
                input.close();
                Files.deleteIfExists(input.path());
                Files.deleteIfExists(dir.resolve(HintFile.fileName(input.fileId())));
            } catch (IOException e) {
                log.error("Compaction: could not remove old segment {}", input.path(), e);
            }
        }
        log.debug("Compaction removed {} old segment(s), repointed {} key(s)", inputs.size(), moved.size());

        try {
            merged.moveTo(dir.resolve(Segment.fileName(mergeId)));
            syncDir(dir);
        } catch (IOException e) {
            log.warn("Compaction: could not rename {} to a .log file, the next startup will finish it",
                    merged.path(), e);
        }
    }

    private static void discard(Segment merged) {
        try {
            merged.close();
        } catch (IOException e) {
            // best effort
            log.debug("Could not close discarded merge segment {}", merged.path(), e);
        }
        try {
            Files.deleteIfExists(merged.path());
        } catch (IOException e) {
            // a leftover merge.tmp is removed on startup
            log.debug("Could not delete discarded merge file {}", merged.path(), e);
        }
    }

    /**
     * Completes or discards a compaction that was interrupted by a crash. A {@code merge.tmp} is
     * incomplete and is deleted. A {@code NNNNNN.merge} was fully written and synced, so it is
     * finished: every segment with a lower id is one of its inputs and is deleted, then the file is
     * renamed to {@code NNNNNN.log}.
     */
    private void finishInterruptedCompaction() throws IOException {
        if (Files.deleteIfExists(dir.resolve(MERGE_TMP))) {
            log.warn("Recovery: discarded incomplete compaction output {}", MERGE_TMP);
        }
        if (Files.deleteIfExists(dir.resolve(HINT_TMP))) {
            log.warn("Recovery: discarded incomplete hint file {}", HINT_TMP);
        }

        List<Integer> mergeIds = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            files.forEach(p -> {
                Matcher m = MERGE_NAME.matcher(p.getFileName().toString());
                if (m.matches()) {
                    mergeIds.add(Integer.parseInt(m.group(1)));
                }
            });
        }
        Collections.sort(mergeIds);

        for (int mergeId : mergeIds) {
            log.warn("Recovery: finishing interrupted compaction {}", mergeFileName(mergeId));
            for (int id : listSegmentIds()) {
                if (id < mergeId) {
                    log.info("Recovery: deleting segment {} replaced by merge {}", id, mergeId);
                    Files.deleteIfExists(dir.resolve(Segment.fileName(id)));
                    Files.deleteIfExists(dir.resolve(HintFile.fileName(id)));
                }
            }
            Files.move(dir.resolve(mergeFileName(mergeId)), dir.resolve(Segment.fileName(mergeId)),
                    StandardCopyOption.ATOMIC_MOVE);
            syncDir(dir);
        }
    }

    /** Deletes hint files whose segment no longer exists, e.g. left by a compaction that never committed. */
    private void removeOrphanedHints() throws IOException {
        Set<Integer> segmentIds = new HashSet<>(listSegmentIds());
        List<Path> orphans = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            files.forEach(p -> {
                Matcher m = HINT_NAME.matcher(p.getFileName().toString());
                if (m.matches() && !segmentIds.contains(Integer.parseInt(m.group(1)))) {
                    orphans.add(p);
                }
            });
        }
        for (Path orphan : orphans) {
            log.info("Recovery: removing orphaned hint file {}", orphan.getFileName());
            Files.deleteIfExists(orphan);
        }
    }

    private static String mergeFileName(int fileId) {
        return String.format("%06d.merge", fileId);
    }

    /** Makes renames and deletes in {@code dir} durable. Not supported on every platform, so best effort. */
    private static void syncDir(Path dir) {
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException e) {
            // best effort
            log.debug("Could not fsync directory {}", dir, e);
        }
    }

    /** Starts a new active segment if the record would push the current one past the limit. */
    private void rollIfNeeded(int recordLength) throws IOException {
        // A record larger than the limit still goes into an empty segment instead of rolling forever.
        if (active.size() > 0 && active.size() + recordLength > maxSegmentBytes) {
            active.sync();
            log.info("Rolling segment {} ({} bytes, limit {}) to segment {}",
                    active.fileId(), active.size(), maxSegmentBytes, active.fileId() + 1);
            // The old segment stays open (and registered) so reads of its keys keep working.
            active = openSegment(active.fileId() + 1);
        }
    }

    private Segment openSegment(int fileId) throws IOException {
        Segment segment = Segment.open(dir, fileId, true);
        segments.put(fileId, segment);
        log.debug("Opened writable segment {}", fileId);
        return segment;
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("store is closed");
        }
    }

}
