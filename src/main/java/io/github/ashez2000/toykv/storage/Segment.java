package io.github.ashez2000.toykv.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Optional;

/**
 * One append-only data file, e.g. {@code data/000001.log}.
 *
 * <p>A segment is either writable (the active segment) or read-only (immutable, older segments).
 * Reads use positional channel reads, so they are thread-safe and never move a shared cursor.
 * {@link #append} and {@link #truncate} are synchronized, but callers such as {@code Bitcask}
 * should still serialize writes themselves so the append offset and keydir update stay together.
 */
public final class Segment implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(Segment.class);

    private final int fileId;
    private volatile Path path;
    private final FileChannel channel;
    private final boolean writable;
    private volatile long size;

    private Segment(int fileId, Path path, FileChannel channel, boolean writable) throws IOException {
        this.fileId = fileId;
        this.path = path;
        this.channel = channel;
        this.writable = writable;
        this.size = channel.size();
    }

    /** File name for a segment id, zero-padded so names sort in id order. */
    public static String fileName(int fileId) {
        return String.format("%06d.log", fileId);
    }

    /**
     * Opens the segment file for {@code fileId} inside {@code dir}.
     *
     * @param writable if true the file is created when missing and opened for appending;
     *                 if false the file must already exist and is opened read-only.
     *                 A writable segment appends at the end of the existing content
     */
    public static Segment open(Path dir, int fileId, boolean writable) throws IOException {
        return openFile(dir.resolve(fileName(fileId)), fileId, writable);
    }

    /** Like {@link #open(Path, int, boolean)} but for an explicit file path, such as a merge temp file. */
    public static Segment openFile(Path path, int fileId, boolean writable) throws IOException {
        FileChannel channel = writable
                // READ and APPEND cannot be combined, so append() writes at the tracked end offset.
                ? FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)
                : FileChannel.open(path, StandardOpenOption.READ);
        try {
            Segment segment = new Segment(fileId, path, channel, writable);
            log.debug("Opened segment id={} path={} writable={} size={}", fileId, path, writable, segment.size);
            return segment;
        } catch (IOException | RuntimeException e) {
            log.error("Failed to initialise segment id={} path={}", fileId, path, e);
            channel.close();
            throw e;
        }
    }

    public int fileId() {
        return fileId;
    }

    public Path path() {
        return path;
    }

    public boolean isWritable() {
        return writable;
    }

    /** Current file size in bytes, which is also the offset the next append will start at. */
    public long size() {
        return size;
    }

    /**
     * Appends bytes to the end of the file.
     *
     * @return the offset at which the bytes were written
     */
    public synchronized long append(byte[] record) throws IOException {
        requireWritable();
        long offset = size;
        ByteBuffer buf = ByteBuffer.wrap(record);
        while (buf.hasRemaining()) {
            channel.write(buf, offset + buf.position());
        }
        size = offset + record.length;
        return offset;
    }

    /**
     * Reads exactly {@code length} bytes starting at {@code offset}.
     *
     * @throws EOFException if the file ends before {@code length} bytes could be read
     */
    public byte[] read(long offset, int length) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(length);
        while (buf.hasRemaining()) {
            int n = channel.read(buf, offset + buf.position());
            if (n < 0) {
                throw new EOFException("segment " + path + " ended at " + (offset + buf.position())
                        + ", expected " + length + " bytes from " + offset);
            }
        }
        return buf.array();
    }

    /**
     * Decodes the record starting at {@code offset}; empty at end of file or on a
     * truncated/corrupt record. Used to scan a segment during recovery and compaction.
     */
    public Optional<RecordCodec.Decoded> readRecord(long offset) throws IOException {
        return RecordCodec.decode(channel, offset);
    }

    /** Cuts the file to {@code newSize} bytes, dropping a torn tail found during recovery. */
    public synchronized void truncate(long newSize) throws IOException {
        requireWritable();
        if (newSize < 0 || newSize > size) {
            throw new IllegalArgumentException("cannot truncate to " + newSize + ", size is " + size);
        }
        log.info("Truncating segment {} from {} to {} bytes", fileId, size, newSize);
        channel.truncate(newSize);
        size = newSize;
    }

    /**
     * Atomically renames the underlying file. The open channel stays valid, so reads and appends
     * continue to work. Used when a compaction output is committed.
     */
    public synchronized void moveTo(Path target) throws IOException {
        Files.move(path, target, StandardCopyOption.ATOMIC_MOVE);
        log.debug("Moved segment {} from {} to {}", fileId, path, target);
        path = target;
    }

    /** Flushes file content to disk. Metadata is not forced, which is enough for appended data. */
    public void sync() throws IOException {
        if (writable) {
            channel.force(false);
        }
    }

    @Override
    public void close() throws IOException {
        log.debug("Closing segment {} ({})", fileId, path);
        channel.close();
    }

    private void requireWritable() {
        if (!writable) {
            throw new IllegalStateException("segment " + path + " is read-only");
        }
    }

}
