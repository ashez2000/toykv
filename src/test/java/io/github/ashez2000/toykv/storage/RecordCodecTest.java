package io.github.ashez2000.toykv.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RecordCodecTest {

    @TempDir
    Path dir;

    private FileChannel channelWith(byte[] content) throws IOException {
        FileChannel channel = FileChannel.open(dir.resolve("f.log"),
                StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        channel.write(ByteBuffer.wrap(content), 0);
        return channel;
    }

    @Test
    void roundTrip() throws IOException {
        Entry entry = new Entry("key", new byte[]{1, 2, 3}, 1234L, false);
        byte[] encoded = RecordCodec.encode(entry);

        try (FileChannel channel = channelWith(encoded)) {
            Optional<RecordCodec.Decoded> decoded = RecordCodec.decode(channel, 0);
            assertTrue(decoded.isPresent());
            Entry out = decoded.get().entry();
            assertEquals("key", out.key());
            assertArrayEquals(new byte[]{1, 2, 3}, out.value());
            assertEquals(1234L, out.timestamp());
            assertFalse(out.isDeleted());
            assertEquals(RecordCodec.HEADER_SIZE + 3, decoded.get().valueOffset());
            assertEquals(encoded.length, decoded.get().nextOffset());
        }
    }

    @Test
    void tombstoneHasNoValue() throws IOException {
        byte[] encoded = RecordCodec.encode(new Entry("k", new byte[]{9, 9}, 1L, true));

        try (FileChannel channel = channelWith(encoded)) {
            Entry out = RecordCodec.decode(channel, 0).orElseThrow().entry();
            assertTrue(out.isDeleted());
            assertEquals(0, out.value().length);
        }
    }

    @Test
    void readsConsecutiveRecordsAndStopsAtEnd() throws IOException {
        byte[] first = RecordCodec.encode(new Entry("a", new byte[]{1}, 1L, false));
        byte[] second = RecordCodec.encode(new Entry("b", new byte[]{2}, 2L, false));
        byte[] both = new byte[first.length + second.length];
        System.arraycopy(first, 0, both, 0, first.length);
        System.arraycopy(second, 0, both, first.length, second.length);

        try (FileChannel channel = channelWith(both)) {
            RecordCodec.Decoded one = RecordCodec.decode(channel, 0).orElseThrow();
            assertEquals("a", one.entry().key());
            RecordCodec.Decoded two = RecordCodec.decode(channel, one.nextOffset()).orElseThrow();
            assertEquals("b", two.entry().key());
            assertTrue(RecordCodec.decode(channel, two.nextOffset()).isEmpty());
        }
    }

    @Test
    void truncatedRecordIsRejected() throws IOException {
        byte[] encoded = RecordCodec.encode(new Entry("key", new byte[]{1, 2, 3}, 1L, false));
        byte[] cut = new byte[encoded.length - 1];
        System.arraycopy(encoded, 0, cut, 0, cut.length);

        try (FileChannel channel = channelWith(cut)) {
            assertTrue(RecordCodec.decode(channel, 0).isEmpty());
        }
    }

    @Test
    void corruptedByteFailsCrc() throws IOException {
        byte[] encoded = RecordCodec.encode(new Entry("key", new byte[]{1, 2, 3}, 1L, false));
        encoded[encoded.length - 1] ^= 0x01;

        try (FileChannel channel = channelWith(encoded)) {
            assertTrue(RecordCodec.decode(channel, 0).isEmpty());
        }
    }

    @Test
    void absurdLengthInHeaderIsRejectedWithoutHugeAllocation() throws IOException {
        byte[] encoded = RecordCodec.encode(new Entry("key", new byte[]{1}, 1L, false));
        // valLen sits after crc (4) + timestamp (8) + keyLen (4)
        ByteBuffer.wrap(encoded).putInt(16, Integer.MAX_VALUE);

        try (FileChannel channel = channelWith(encoded)) {
            assertTrue(RecordCodec.decode(channel, 0).isEmpty());
        }
    }

}
