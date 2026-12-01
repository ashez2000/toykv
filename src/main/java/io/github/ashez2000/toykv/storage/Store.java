package io.github.ashez2000.toykv.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Optional;

/** String key/value store persisted on disk by {@link Bitcask}. */
public class Store implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(Store.class);

    private final Bitcask bitcask;

    /** Opens (or creates) a store whose files live in {@code dir}, recovering any existing data. */
    public Store(Path dir) throws IOException {
        log.info("Initialising store at {}", dir.toAbsolutePath());
        this.bitcask = new Bitcask(dir);
    }

    public Optional<String> get(String key) throws IOException {
        return bitcask.get(key).map(bytes -> new String(bytes, StandardCharsets.UTF_8));
    }

    public void set(String key, String value) throws IOException {
        bitcask.put(key, value.getBytes(StandardCharsets.UTF_8));
    }

    /** @return true if the key existed */
    public boolean del(String key) throws IOException {
        return bitcask.delete(key);
    }

    @Override
    public void close() throws IOException {
        bitcask.close();
    }

}
