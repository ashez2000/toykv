package io.github.ashez2000.toykv.storage;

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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
 * deletes the old files. Reads and writes continue while it copies data.
 */
public final class Bitcask implements AutoCloseable {

    public static final long DEFAULT_MAX_SEGMENT_BYTES = 64L * 1024 * 1024;

    private static final Pattern SEGMENT_NAME = Pattern.compile("(\\d{1,9})\\.log");
    /** A finished compaction output that has not yet replaced the old segments. */
    private static final Pattern MERGE_NAME = Pattern.compile("(\\d{1,9})\\.merge");
    /** A compaction output still being written; discarded on startup. */
    private static final String MERGE_TMP = "merge.tmp";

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

        Files.createDirectories(dir);
        try {
            finishInterruptedCompaction();
            this.active = recover();
        } catch (IOException | RuntimeException e) {
            closeQuietly();
            throw e;
        }
    }

    /**
     * Rebuilds the keydir by scanning every segment in id order, then returns the segment to
     * append to (the highest id, or a new {@code 000001.log} for an empty directory).
     */
    private Segment recover() throws IOException {
        List<Integer> ids = listSegmentIds();
        if (ids.isEmpty()) {
            return openSegment(1);
        }

        int lastId = ids.get(ids.size() - 1);
        for (int id : ids) {
            boolean isLast = id == lastId;
            Segment segment = Segment.open(dir, id, isLast);
            segments.put(id, segment);
            scan(segment, isLast);
        }
        return segments.get(lastId);
    }

    /** Replays one segment into the keydir. */
    private void scan(Segment segment, boolean isLast) throws IOException {
        long offset = 0;
        while (true) {
            Optional<RecordCodec.Decoded> next = segment.readRecord(offset);
            if (next.isEmpty()) {
                break;
            }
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

        if (offset < segment.size()) {
            long bad = segment.size() - offset;
            if (isLast) {
                // Torn write from a crash: cut it off so new appends don't land after garbage.
                System.err.println("recovery: truncating " + bad + " unreadable bytes at offset " + offset
                        + " of " + segment.path());
                segment.truncate(offset);
            } else {
                System.err.println("recovery: ignoring " + bad + " unreadable bytes at offset " + offset
                        + " of " + segment.path());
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
            } catch (IOException ignored) {
                // already failing; nothing useful to do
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
        }
    }

    /** Returns the current value for {@code key}, or empty if it is absent or deleted. */
    public Optional<byte[]> get(String key) throws IOException {
        Objects.requireNonNull(key, "key");
        KeyDirEntry loc = keyDir.get(key);
        if (loc == null) {
            return Optional.empty();
        }
        while (true) {
            Segment segment = segments.get(loc.fileId());
            try {
                if (segment == null) {
                    throw new ClosedChannelException();
                }
                return Optional.of(segment.read(loc.valueOffset(), loc.valueSize()));
            } catch (ClosedChannelException e) {
                // A compaction may have moved this key and closed its old segment between our keydir
                // lookup and the read. If the keydir entry changed, read from the new location.
                KeyDirEntry current = keyDir.get(key);
                if (current == null) {
                    return Optional.empty();
                }
                if (current.equals(loc)) {
                    throw new IOException("segment " + loc.fileId() + " is unavailable for key " + key, e);
                }
                loc = current;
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
                return false;
            }
            byte[] record = RecordCodec.encode(new Entry(key, new byte[0], System.currentTimeMillis(), true));
            rollIfNeeded(record.length);
            active.append(record);
            keyDir.remove(key);
            active.sync();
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
                return;
            }
            closed = true;
            IOException failure = null;
            try {
                active.sync();
            } catch (IOException e) {
                failure = e;
            }
            for (Segment s : segments.values()) {
                try {
                    s.close();
                } catch (IOException e) {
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
        compactionLock.lock();
        try {
            return runCompaction();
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
                return 0;
            }
            mergeId = oldActive.fileId() + 1;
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

            // Phase 3 (write lock): commit, repoint the keydir, drop the old segments.
            synchronized (writeLock) {
                if (closed) {
                    return 0;
                }
                merged.moveTo(dir.resolve(mergeFileName(mergeId))); // commit point
                committed = true;
                syncDir(dir);
                install(inputs, merged, mergeId, moved);
                return inputBytes - merged.size();
            }
        } catch (IOException e) {
            if (closing) {
                return 0; // close() closed the files under us; nothing was committed
            }
            throw e;
        } finally {
            if (!committed) {
                discard(merged);
            }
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
            } catch (IOException e) {
                System.err.println("compaction: could not remove " + input.path() + ": " + e.getMessage());
            }
        }

        try {
            merged.moveTo(dir.resolve(Segment.fileName(mergeId)));
            syncDir(dir);
        } catch (IOException e) {
            System.err.println("compaction: could not rename " + merged.path() + ": " + e.getMessage()
                    + " (it will be finished on the next startup)");
        }
    }

    private static void discard(Segment merged) {
        try {
            merged.close();
        } catch (IOException ignored) {
            // best effort
        }
        try {
            Files.deleteIfExists(merged.path());
        } catch (IOException ignored) {
            // a leftover merge.tmp is removed on startup
        }
    }

    /**
     * Completes or discards a compaction that was interrupted by a crash. A {@code merge.tmp} is
     * incomplete and is deleted. A {@code NNNNNN.merge} was fully written and synced, so it is
     * finished: every segment with a lower id is one of its inputs and is deleted, then the file is
     * renamed to {@code NNNNNN.log}.
     */
    private void finishInterruptedCompaction() throws IOException {
        Files.deleteIfExists(dir.resolve(MERGE_TMP));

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
            System.err.println("recovery: finishing interrupted compaction " + mergeFileName(mergeId));
            for (int id : listSegmentIds()) {
                if (id < mergeId) {
                    Files.deleteIfExists(dir.resolve(Segment.fileName(id)));
                }
            }
            Files.move(dir.resolve(mergeFileName(mergeId)), dir.resolve(Segment.fileName(mergeId)),
                    StandardCopyOption.ATOMIC_MOVE);
            syncDir(dir);
        }
    }

    private static String mergeFileName(int fileId) {
        return String.format("%06d.merge", fileId);
    }

    /** Makes renames and deletes in {@code dir} durable. Not supported on every platform, so best effort. */
    private static void syncDir(Path dir) {
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException ignored) {
            // best effort
        }
    }

    /** Starts a new active segment if the record would push the current one past the limit. */
    private void rollIfNeeded(int recordLength) throws IOException {
        // A record larger than the limit still goes into an empty segment instead of rolling forever.
        if (active.size() > 0 && active.size() + recordLength > maxSegmentBytes) {
            active.sync();
            // The old segment stays open (and registered) so reads of its keys keep working.
            active = openSegment(active.fileId() + 1);
        }
    }

    private Segment openSegment(int fileId) throws IOException {
        Segment segment = Segment.open(dir, fileId, true);
        segments.put(fileId, segment);
        return segment;
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("store is closed");
        }
    }

}
