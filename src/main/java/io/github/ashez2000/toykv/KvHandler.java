package io.github.ashez2000.toykv;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import io.github.ashez2000.toykv.storage.Store;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
    private static final String REPLICATED_HEADER = "X-Replicated";

    private final HttpClient http = HttpClient.newHttpClient();
    private final Store store;
    private final String[] peers;

    public KvHandler(Store store, String[] peers) {
        this.store = store;
        this.peers = peers;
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
        replicate(exchange, "PUT", value);
        send(exchange, 201, "");
    }

    private void handleDelete(HttpExchange exchange, String key) throws IOException {
        boolean deleted = store.del(key);
        if (deleted) {
            log.info("DELETE key={} -> 204", key);
            replicate(exchange, "DELETE", null);
            send(exchange, 204, "");
        } else {
            log.info("DELETE key={} -> 404", key);
            send(exchange, 404, "not found");
        }
    }

    /** Forwards a write to all peers unless this request is itself a replica. */
    private void replicate(HttpExchange exchange, String method, String body) {
        if ("true".equalsIgnoreCase(exchange.getRequestHeaders().getFirst(REPLICATED_HEADER))) {
            log.debug("Request is a replica, not forwarding");
            return;
        }

        String rawPath = exchange.getRequestURI().getRawPath();
        HttpRequest.BodyPublisher publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body);

        for (String peer : peers) {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(peer + rawPath))
                    .header(REPLICATED_HEADER, "true")
                    .method(method, publisher)
                    .build();
            try {
                HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
                if (response.statusCode() >= 400) {
                    log.warn("Replication {} {} to {} returned status {}", method, rawPath, peer, response.statusCode());
                } else {
                    log.debug("Replicated {} {} to {} (status {})", method, rawPath, peer, response.statusCode());
                }
            } catch (IOException e) {
                log.error("Replication {} {} to {} failed", method, rawPath, peer, e);
            } catch (InterruptedException e) {
                log.warn("Replication to {} interrupted", peer);
                Thread.currentThread().interrupt();
                return;
            }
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
