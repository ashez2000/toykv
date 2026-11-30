package io.github.ashez2000.toykv.storage;

/**
 * Location of the latest value for a key.
 *
 * @param fileId      id of the segment file holding the record
 * @param valueOffset absolute offset of the value bytes within that file (not the record start)
 * @param valueSize   number of value bytes
 * @param timestamp   timestamp of the record, used to resolve ordering during recovery
 */
public record KeyDirEntry(int fileId, long valueOffset, int valueSize, long timestamp) {
}
