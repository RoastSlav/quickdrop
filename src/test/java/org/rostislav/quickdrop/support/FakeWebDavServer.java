package org.rostislav.quickdrop.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * In-memory WebDAV endpoint covering the verbs the storage backend uses, so tests can run
 * a remote backend end to end.
 */
public class FakeWebDavServer implements AutoCloseable {

    public final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    /** When set, every request that would store or replace an object is refused. */
    public volatile boolean failWrites;

    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool();

    public FakeWebDavServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.setExecutor(executor);
        server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        try (exchange) {
            byte[] body = exchange.getRequestBody().readAllBytes();
            if (failWrites && (method.equals("PUT") || method.equals("MOVE"))) {
                exchange.sendResponseHeaders(500, -1);
                return;
            }
            byte[] stored = objects.get(path);
            switch (method) {
                case "PUT" -> {
                    objects.put(path, body);
                    exchange.sendResponseHeaders(201, -1);
                }
                case "GET" -> {
                    if (stored == null) {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                    exchange.sendResponseHeaders(200, stored.length == 0 ? -1 : stored.length);
                    exchange.getResponseBody().write(stored);
                }
                case "HEAD" -> exchange.sendResponseHeaders(stored == null ? 404 : 200, -1);
                case "DELETE" -> exchange.sendResponseHeaders(objects.remove(path) == null ? 404 : 204, -1);
                case "MOVE" -> {
                    if (stored == null) {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                    String destination = URI.create(exchange.getRequestHeaders().getFirst("Destination")).getPath();
                    objects.put(destination, stored);
                    objects.remove(path);
                    exchange.sendResponseHeaders(201, -1);
                }
                default -> exchange.sendResponseHeaders(405, -1);
            }
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
