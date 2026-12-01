package io.github.ashez2000.toykv.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.zip.CRC32;

/**
 * Encodes and decodes Bitcask records.
 *
 * <pre>
 * | crc32 (4) | timestamp (8) | keyLen (4) | valLen (4) | flags (1) | key | value |
 * </pre>
 *
 * The CRC covers every byte after the CRC field. {@code flags} bit 0 marks a tombstone.
 * All integers are big-endian.
 */
public final class RecordCodec {

    private static final Logger log = LoggerFactory.getLogger(RecordCodec.class);

    /** Size of the fixed header: crc (4) + timestamp (8) + keyLen (4) + valLen (4) + flags (1). */
    public static final int HEADER_SIZE = 4 + 8 + 4 + 4 + 1;

    private static final int CRC_SIZE = 4;
    private static final byte FLAG_TOMBSTONE = 0x01;

    private RecordCodec() {
    }

    /**
     * Result of a successful decode.
     *
     * @param entry       the decoded entry
     * @param valueOffset absolute file offset where the value bytes start
     * @param nextOffset  absolute file offset of the record following this one
     */
    public record Decoded(Entry entry, long valueOffset, long nextOffset) {
    }

    public static byte[] encode(Entry entry) {
        byte[] key = entry.key().getBytes(StandardCharsets.UTF_8);
        byte[] value = entry.isDeleted() ? new byte[0] : entry.value();

        ByteBuffer buf = ByteBuffer.allocate(HEADER_SIZE + key.length + value.length);
        buf.position(CRC_SIZE); // leave room for the CRC
        buf.putLong(entry.timestamp());
        buf.putInt(key.length);
        buf.putInt(value.length);
        buf.put(entry.isDeleted() ? FLAG_TOMBSTONE : 0);
        buf.put(key);
        buf.put(value);

        CRC32 crc = new CRC32();
        crc.update(buf.array(), CRC_SIZE, buf.capacity() - CRC_SIZE);
        buf.putInt(0, (int) crc.getValue());

        return buf.array();
    }

    /**
     * Reads one record starting at {@code offset}.
     *
     * @return the decoded record, or empty if {@code offset} is at the end of the file, the
     * record is truncated, or it is corrupt (bad lengths or CRC mismatch). Callers should treat
     * empty as "stop reading this file here".
     */
    public static Optional<Decoded> decode(FileChannel channel, long offset) throws IOException {
        long fileSize = channel.size();
        if (offset < 0 || fileSize - offset < HEADER_SIZE) {
            return Optional.empty();
        }

        ByteBuffer header = ByteBuffer.allocate(HEADER_SIZE);
        if (!readFully(channel, header, offset)) {
            log.debug("Truncated record header at offset {}", offset);
            return Optional.empty();
        }
        header.flip();

        int storedCrc = header.getInt();
        long timestamp = header.getLong();
        int keyLen = header.getInt();
        int valLen = header.getInt();
        byte flags = header.get();

        // Validate lengths against the file size before allocating, so a corrupt header
        // cannot trigger a huge allocation.
        if (keyLen < 0 || valLen < 0) {
            log.debug("Invalid record lengths at offset {}: keyLen={} valLen={}", offset, keyLen, valLen);
            return Optional.empty();
        }
        long bodyLen = (long) keyLen + valLen;
        if (bodyLen > fileSize - offset - HEADER_SIZE) {
            log.debug("Truncated record body at offset {}: needs {} bytes, {} available",
                    offset, bodyLen, fileSize - offset - HEADER_SIZE);
            return Optional.empty();
        }

        ByteBuffer body = ByteBuffer.allocate((int) bodyLen);
        if (!readFully(channel, body, offset + HEADER_SIZE)) {
            log.debug("Unexpected end of file reading record body at offset {}", offset);
            return Optional.empty();
        }

        CRC32 crc = new CRC32();
        crc.update(header.array(), CRC_SIZE, HEADER_SIZE - CRC_SIZE);
        crc.update(body.array(), 0, body.capacity());
        if ((int) crc.getValue() != storedCrc) {
            log.warn("CRC mismatch for record at offset {}: stored={} computed={}",
                    offset, Integer.toHexString(storedCrc), Integer.toHexString((int) crc.getValue()));
            return Optional.empty();
        }

        String key = new String(body.array(), 0, keyLen, StandardCharsets.UTF_8);
        byte[] value = new byte[valLen];
        System.arraycopy(body.array(), keyLen, value, 0, valLen);
        boolean deleted = (flags & FLAG_TOMBSTONE) != 0;

        long valueOffset = offset + HEADER_SIZE + keyLen;
        long nextOffset = offset + HEADER_SIZE + bodyLen;
        return Optional.of(new Decoded(new Entry(key, value, timestamp, deleted), valueOffset, nextOffset));
    }

    /** Positional read that fills the buffer; returns false if EOF is hit first. */
    private static boolean readFully(FileChannel channel, ByteBuffer buf, long position) throws IOException {
        while (buf.hasRemaining()) {
            int n = channel.read(buf, position + buf.position());
            if (n < 0) {
                return false;
            }
        }
        return true;
    }

}
