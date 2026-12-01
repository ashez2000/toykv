package io.github.ashez2000.toykv.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.zip.CRC32;
import java.util.zip.CheckedOutputStream;

/**
 * A hint file lists where each record of a segment's data file lives, without the values, so
 * startup can rebuild the keydir without reading the whole data file.
 *
 * <pre>
 * entries: | timestamp (8) | valueSize (4) | valueOffset (8) | keyLen (4) | key | ...
 * footer:  | entryCount (4) | dataSize (8) | crc32 (4) |
 * </pre>
 *
 * The CRC covers everything before it. {@code dataSize} is the size of the data file the hint
 * describes. A hint is only a cache: {@link #read} returns empty for a missing, incomplete,
 * corrupt or outdated hint, and the caller then scans the data file instead.
 */
public final class HintFile {

    private static final Logger log = LoggerFactory.getLogger(HintFile.class);

    private static final int FOOTER_SIZE = 4 + 8 + 4;
    private static final int ENTRY_HEADER_SIZE = 8 + 4 + 8 + 4;

    private HintFile() {
    }

    /** One record's location in the data file. */
    public record Item(String key, long valueOffset, int valueSize, long timestamp) {
    }

    public static String fileName(int fileId) {
        return String.format("%06d.hint", fileId);
    }

    /** Writes and syncs a hint file at {@code file}, replacing any existing file. */
    public static void write(Path file, Collection<Item> items, long dataSize) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            OutputStream buffered = new BufferedOutputStream(Channels.newOutputStream(channel), 64 * 1024);
            CheckedOutputStream checked = new CheckedOutputStream(buffered, new CRC32());
            DataOutputStream out = new DataOutputStream(checked);

            for (Item item : items) {
                byte[] key = item.key().getBytes(StandardCharsets.UTF_8);
                out.writeLong(item.timestamp());
                out.writeInt(item.valueSize());
                out.writeLong(item.valueOffset());
                out.writeInt(key.length);
                out.write(key);
            }
            out.writeInt(items.size());
            out.writeLong(dataSize);
            out.flush();

            int crc = (int) checked.getChecksum().getValue();
            DataOutputStream tail = new DataOutputStream(buffered);
            tail.writeInt(crc);
            tail.flush();
            channel.force(true);
        }
        log.debug("Wrote hint {} items={} dataSize={}", file, items.size(), dataSize);
    }

    /**
     * Reads a hint file.
     *
     * @param expectedDataSize current size of the data file; a hint written for a different size is rejected
     * @return the items, or empty if the file is missing, incomplete, corrupt or for a different data file size
     */
    public static Optional<List<Item>> read(Path file, long expectedDataSize) {
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            log.debug("No hint file {}", file);
            return Optional.empty();
        } catch (IOException e) {
            log.warn("Recovery: cannot read hint {}", file, e);
            return Optional.empty();
        }

        Optional<List<Item>> items = parse(bytes, expectedDataSize);
        if (items.isEmpty()) {
            log.warn("Recovery: ignoring invalid or outdated hint {}", file);
        } else {
            log.debug("Read hint {} with {} item(s)", file, items.get().size());
        }
        return items;
    }

    private static Optional<List<Item>> parse(byte[] bytes, long expectedDataSize) {
        if (bytes.length < FOOTER_SIZE) {
            return Optional.empty();
        }

        ByteBuffer buf = ByteBuffer.wrap(bytes);
        int footerStart = bytes.length - FOOTER_SIZE;

        CRC32 crc = new CRC32();
        crc.update(bytes, 0, bytes.length - 4);
        if ((int) crc.getValue() != buf.getInt(bytes.length - 4)) {
            return Optional.empty();
        }

        int count = buf.getInt(footerStart);
        long dataSize = buf.getLong(footerStart + 4);
        if (dataSize != expectedDataSize || count < 0) {
            return Optional.empty();
        }

        List<Item> items = new ArrayList<>(Math.min(count, 1 << 16));
        buf.limit(footerStart);
        for (int i = 0; i < count; i++) {
            if (buf.remaining() < ENTRY_HEADER_SIZE) {
                return Optional.empty();
            }
            long timestamp = buf.getLong();
            int valueSize = buf.getInt();
            long valueOffset = buf.getLong();
            int keyLen = buf.getInt();
            if (keyLen < 0 || valueSize < 0 || valueOffset < 0 || keyLen > buf.remaining()
                    || valueOffset + valueSize > dataSize) {
                return Optional.empty();
            }
            byte[] key = new byte[keyLen];
            buf.get(key);
            items.add(new Item(new String(key, StandardCharsets.UTF_8), valueOffset, valueSize, timestamp));
        }
        if (buf.hasRemaining()) {
            return Optional.empty();
        }
        return Optional.of(items);
    }

}
