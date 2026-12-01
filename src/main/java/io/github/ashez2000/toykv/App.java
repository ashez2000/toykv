package io.github.ashez2000.toykv;

import com.sun.net.httpserver.HttpServer;
import io.github.ashez2000.toykv.storage.Store;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.Executors;

public class App {

    private static final Logger log = LoggerFactory.getLogger(App.class);

    public static void main(String[] args) throws IOException {
        String port = args[0];
        String[] peers = Arrays.copyOfRange(args, 1, args.length);
        log.info("Starting node port={} peers={}", port, Arrays.toString(peers));

        // One data directory per node, so several nodes can run on one machine.
        Store store = new Store(Path.of("data", port));

        HttpServer server = HttpServer.create(new InetSocketAddress(Integer.parseInt(port)), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", new KvHandler(store, peers));
        server.start();

        // Stop accepting requests (letting in-flight ones finish for up to 1s), then flush and close the store.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutdown requested, stopping HTTP server");
            server.stop(1);
            try {
                store.close();
                log.info("Shutdown complete");
            } catch (IOException e) {
                log.error("Failed to close store", e);
            }
        }));

        log.info("Server started on port {}", port);
    }

}
