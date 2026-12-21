package io.github.ashez2000.toykv;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import io.github.ashez2000.toykv.storage.Store;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * HTTP API:
 * <pre>
 * GET    /kv/{key}   200 value | 404
 * PUT    /kv/{key}   201 (body is the value)
 * DELETE /kv/{key}   204 | 404
 * GET    /ping       200 PONG
 * </pre>
 */
public class KvHandler implements HttpHandler {

    private static final Logger log = LoggerFactory.getLogger(KvHandler.class);

    private static final String KV_PREFIX = "/kv/";

    private final Store store;

    public KvHandler(Store store) {
        this.store = store;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        try {
            log.debug("Request {} {} from {}", exchange.getRequestMethod(), exchange.getRequestURI(),
                    exchange.getRemoteAddress());
            route(exchange);
        } catch (Exception e) {
            log.error("Unhandled error serving {} {}", exchange.getRequestMethod(), exchange.getRequestURI(), e);
            send(exchange, 500, "internal error");
        } finally {
            exchange.close();
        }
    }

    private void route(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();

        if (path.equals("/ping")) {
            if (method.equals("GET")) {
                send(exchange, 200, "PONG");
            } else {
                send(exchange, 405, "method not allowed");
            }
            return;
        }

        if (!path.startsWith(KV_PREFIX) || path.length() == KV_PREFIX.length()) {
            log.debug("Unknown path {}", path);
            send(exchange, 404, "not found");
            return;
        }

        String key = path.substring(KV_PREFIX.length());

        switch (method) {
            case "GET" -> handleGet(exchange, key);
            case "PUT" -> handlePut(exchange, key);
            case "DELETE" -> handleDelete(exchange, key);
            default -> {
                log.warn("Method {} not allowed for {}", method, path);
                exchange.getResponseHeaders().set("Allow", "GET, PUT, DELETE");
                send(exchange, 405, "method not allowed");
            }
        }
    }

    private void handleGet(HttpExchange exchange, String key) throws IOException {
        Optional<String> value = store.get(key);
        if (value.isPresent()) {
            log.info("GET key={} -> 200", key);
            send(exchange, 200, value.get());
        } else {
            log.info("GET key={} -> 404", key);
            send(exchange, 404, "not found");
        }
    }

    private void handlePut(HttpExchange exchange, String key) throws IOException {
        String value = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        store.set(key, value);
        log.info("PUT key={} valueLength={} -> 201", key, value.length());
        send(exchange, 201, "");
    }

    private void handleDelete(HttpExchange exchange, String key) throws IOException {
        boolean deleted = store.del(key);
        if (deleted) {
            log.info("DELETE key={} -> 204", key);
            send(exchange, 204, "");
        } else {
            log.info("DELETE key={} -> 404", key);
            send(exchange, 404, "not found");
        }
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        // -1 means "no response body"; 0 would mean chunked encoding
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        }
    }

}
