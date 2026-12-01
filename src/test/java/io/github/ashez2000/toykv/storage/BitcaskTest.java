package io.github.ashez2000.toykv.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BitcaskTest {

    @TempDir
    Path dir;

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String str(Optional<byte[]> value) {
        return new String(value.orElseThrow(), StandardCharsets.UTF_8);
    }

    private List<String> fileNames(String suffix) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(suffix)).sorted().toList();
        }
    }

    @Test
    void putGetOverwriteAndDelete() throws IOException {
        try (Bitcask db = new Bitcask(dir)) {
            assertTrue(db.get("a").isEmpty());

            db.put("a", bytes("1"));
            assertEquals("1", str(db.get("a")));

            db.put("a", bytes("2"));
            assertEquals("2", str(db.get("a")));
            assertEquals(1, db.size());

            assertTrue(db.delete("a"));
            assertTrue(db.get("a").isEmpty());
            assertFalse(db.containsKey("a"));
            assertFalse(db.delete("a"), "deleting a missing key returns false");
        }
    }

    @Test
    void emptyValueIsDistinctFromMissing() throws IOException {
        try (Bitcask db = new Bitcask(dir)) {
            db.put("empty", new byte[0]);
            assertArrayEquals(new byte[0], db.get("empty").orElseThrow());
        }
    }

    @Test
    void dataSurvivesReopen() throws IOException {
        try (Bitcask db = new Bitcask(dir)) {
            db.put("a", bytes("1"));
            db.put("b", bytes("2"));
            db.put("a", bytes("3"));
            db.delete("b");
        }
        try (Bitcask db = new Bitcask(dir)) {
            assertEquals("3", str(db.get("a")));
            assertTrue(db.get("b").isEmpty(), "a delete must not be undone by recovery");
            assertEquals(1, db.size());
        }
    }

    @Test
    void rollsToNewSegmentsAndRecoversAcrossThem() throws IOException {
        try (Bitcask db = new Bitcask(dir, 100)) {
            for (int i = 0; i < 20; i++) {
                db.put("key" + i, bytes("value-" + i));
            }
            for (int i = 0; i < 20; i++) {
                assertEquals("value-" + i, str(db.get("key" + i)));
            }
        }
        assertTrue(fileNames(".log").size() > 1, "expected more than one segment");

        try (Bitcask db = new Bitcask(dir, 100)) {
            assertEquals(20, db.size());
            for (int i = 0; i < 20; i++) {
                assertEquals("value-" + i, str(db.get("key" + i)));
            }
        }
    }

    @Test
    void tornTailIsTruncatedOnRecoveryAndStoreStaysWritable() throws IOException {
        try (Bitcask db = new Bitcask(dir)) {
            db.put("a", bytes("1"));
        }
        Path log = dir.resolve(Segment.fileName(1));
        long goodSize = Files.size(log);
        // Simulates a crash in the middle of a write: a few bytes that are not a full record.
        Files.write(log, new byte[]{1, 2, 3, 4, 5}, StandardOpenOption.APPEND);

        try (Bitcask db = new Bitcask(dir)) {
            assertEquals("1", str(db.get("a")));
            assertEquals(goodSize, Files.size(log), "garbage tail should be cut off");

            db.put("b", bytes("2"));
        }
        try (Bitcask db = new Bitcask(dir)) {
            assertEquals("1", str(db.get("a")));
            assertEquals("2", str(db.get("b")));
        }
    }

    @Test
    void corruptRecordIsIgnoredByRecovery() throws IOException {
        try (Bitcask db = new Bitcask(dir)) {
            db.put("a", bytes("1"));
            db.put("b", bytes("2"));
        }
        Path log = dir.resolve(Segment.fileName(1));
        byte[] content = Files.readAllBytes(log);
        content[content.length - 1] ^= 0x7F; // flip bits in the last record's value
        Files.write(log, content);

        try (Bitcask db = new Bitcask(dir)) {
            assertEquals("1", str(db.get("a")));
            assertTrue(db.get("b").isEmpty(), "record failing its CRC must not be loaded");
        }
    }

    @Test
    void compactionKeepsLiveDataAndReclaimsSpace() throws IOException {
        try (Bitcask db = new Bitcask(dir)) {
            for (int i = 0; i < 50; i++) {
                db.put("hot", bytes("version-" + i));
            }
            db.put("gone", bytes("x"));
            db.delete("gone");
            db.put("cold", bytes("stay"));

            long reclaimed = db.compact();
            assertTrue(reclaimed > 0, "overwritten and deleted records should be reclaimed");

            assertEquals("version-49", str(db.get("hot")));
            assertEquals("stay", str(db.get("cold")));
            assertTrue(db.get("gone").isEmpty());

            // Writes after compaction go to the new active segment.
            db.put("after", bytes("ok"));
            assertEquals("ok", str(db.get("after")));
        }

        assertFalse(fileNames(".hint").isEmpty(), "compaction should leave a hint file");
        assertTrue(fileNames(".merge").isEmpty());
        assertFalse(Files.exists(dir.resolve("merge.tmp")));

        try (Bitcask db = new Bitcask(dir)) {
            assertEquals("version-49", str(db.get("hot")));
            assertEquals("stay", str(db.get("cold")));
            assertEquals("ok", str(db.get("after")));
            assertTrue(db.get("gone").isEmpty());
            assertEquals(3, db.size());
        }
    }

    @Test
    void compactionOfEmptyStoreDoesNothing() throws IOException {
        try (Bitcask db = new Bitcask(dir)) {
            assertEquals(0, db.compact());
        }
    }

    @Test
    void invalidHintFallsBackToScanningDataFile() throws IOException {
        try (Bitcask db = new Bitcask(dir)) {
            db.put("a", bytes("1"));
            db.put("a", bytes("2"));
            db.compact();
            db.put("b", bytes("3")); // lives in a later segment so the merged segment is not "last"
        }
        for (String hint : fileNames(".hint")) {
            Files.write(dir.resolve(hint), new byte[]{9, 9, 9}); // too short / bad CRC
        }

        try (Bitcask db = new Bitcask(dir)) {
            assertEquals("2", str(db.get("a")));
            assertEquals("3", str(db.get("b")));
        }
    }

    @Test
    void leftoverMergeTmpIsDiscardedOnStartup() throws IOException {
        try (Bitcask db = new Bitcask(dir)) {
            db.put("a", bytes("1"));
        }
        Files.write(dir.resolve("merge.tmp"), new byte[]{1, 2, 3});

        try (Bitcask db = new Bitcask(dir)) {
            assertEquals("1", str(db.get("a")));
        }
        assertFalse(Files.exists(dir.resolve("merge.tmp")));
    }

    @Test
    void orphanedHintIsRemovedOnStartup() throws IOException {
        try (Bitcask db = new Bitcask(dir)) {
            db.put("a", bytes("1"));
        }
        Path orphan = dir.resolve(HintFile.fileName(42));
        Files.write(orphan, new byte[]{1});

        try (Bitcask db = new Bitcask(dir)) {
            assertEquals("1", str(db.get("a")));
        }
        assertFalse(Files.exists(orphan));
    }

    @Test
    void operationsAfterCloseFail() throws IOException {
        Bitcask db = new Bitcask(dir);
        db.close();
        db.close(); // closing twice is allowed

        assertThrows(IllegalStateException.class, () -> db.put("a", bytes("1")));
        assertThrows(IllegalStateException.class, () -> db.delete("a"));
    }

    @Test
    void rejectsNonPositiveSegmentLimit() {
        assertThrows(IllegalArgumentException.class, () -> new Bitcask(dir, 0));
    }

}
