package io.github.ashez2000.toykv.storage;

/**
 * A single key/value record as stored in a Bitcask data file.
 * A deleted key is stored as a tombstone entry with {@code isDeleted} set to true and an empty value.
 *
 * @param key       the key, encoded as UTF-8 when written to disk
 * @param value     the value bytes; empty for a tombstone
 * @param timestamp the write time in milliseconds since the Unix epoch
 * @param isDeleted true if this entry is a tombstone marking the key as deleted
 */
public record Entry(String key, byte[] value, long timestamp, boolean isDeleted) {
}
