package io.github.ashez2000.toykv;

import com.sun.net.httpserver.HttpServer;
import io.github.ashez2000.toykv.storage.Store;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.Executors;

public class App {

    public static void main(String[] args) throws IOException {
        String port = args[0];
        String[] peers = Arrays.copyOfRange(args, 1, args.length);

        // One data directory per node, so several nodes can run on one machine.
        Store store = new Store(Path.of("data", port));

        HttpServer server = HttpServer.create(new InetSocketAddress(Integer.parseInt(port)), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", new KvHandler(store, peers));
        server.start();

        // Stop accepting requests (letting in-flight ones finish for up to 1s), then flush and close the store.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop(1);
            try {
                store.close();
            } catch (IOException e) {
                System.err.println("failed to close store: " + e.getMessage());
            }
        }));

        System.out.println("Server started on port " + port);
    }

}
