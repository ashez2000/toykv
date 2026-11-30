package io.github.ashez2000.toykv.storage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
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
 * <p>Not implemented yet: compaction (Step 9).
 */
public final class Bitcask implements AutoCloseable {

    public static final long DEFAULT_MAX_SEGMENT_BYTES = 64L * 1024 * 1024;

    private static final Pattern SEGMENT_NAME = Pattern.compile("(\\d{1,9})\\.log");

    private final Path dir;
    private final long maxSegmentBytes;
    private final Map<Integer, Segment> segments = new ConcurrentHashMap<>();
    private final Map<String, KeyDirEntry> keyDir = new ConcurrentHashMap<>();
    private final Object writeLock = new Object();

    private Segment active; // guarded by writeLock for writes; reads use the segments map
    private boolean closed; // guarded by writeLock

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
        Segment segment = segments.get(loc.fileId());
        if (segment == null) {
            throw new IOException("keydir points at missing segment " + loc.fileId() + " for key " + key);
        }
        return Optional.of(segment.read(loc.valueOffset(), loc.valueSize()));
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
