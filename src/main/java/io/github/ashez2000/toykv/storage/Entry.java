package io.github.ashez2000.toykv.storage;

public record Entry(String key, byte[] value, long timestamp, boolean isDeleted)
        implements Comparable<Entry> {

    @Override
    public int compareTo(Entry other) {
        int keyCompare = this.key.compareTo(other.key);
        if (keyCompare != 0) {
            return keyCompare;
        }
        // Newer timestamps come first so reads always find the latest version
        return Long.compare(other.timestamp, this.timestamp);
    }

}
