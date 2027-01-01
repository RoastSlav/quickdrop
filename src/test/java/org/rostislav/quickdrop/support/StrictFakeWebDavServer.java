package org.rostislav.quickdrop.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Minimal in-memory WebDAV server. As RFC 4918 requires, writing into a collection that does not
 * exist answers 409 and deleting a missing resource answers 404.
 */
public final class StrictFakeWebDavServer implements AutoCloseable {
    private static final String ROOT = "/dav";

    private final Map<String, byte[]> files = new ConcurrentHashMap<>();
    private final Set<String> collections = ConcurrentHashMap.newKeySet();
    private final AtomicInteger puts = new AtomicInteger();
    private final HttpServer server;

    public StrictFakeWebDavServer() throws IOException {
        collections.add(ROOT);
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    public String url() {
        return "http://localhost:" + server.getAddress().getPort() + ROOT + "/";
    }

    /** Keys of the stored files, relative to {@link #url()}. */
    public Set<String> keys() {
        return files.keySet().stream().map(path -> path.substring(ROOT.length() + 1))
                .collect(java.util.stream.Collectors.toSet());
    }

    public int putCount() {
        return puts.get();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String raw = exchange.getRequestURI().getPath();
        String path = raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
        byte[] body = exchange.getRequestBody().readAllBytes();
        try (exchange) {
            switch (exchange.getRequestMethod()) {
                case "PUT" -> {
                    puts.incrementAndGet();
                    if (!collections.contains(parent(path))) {
                        respond(exchange, 409);
                    } else {
                        files.put(path, body);
                        respond(exchange, 201);
                    }
                }
                case "GET" -> {
                    byte[] content = files.get(path);
                    if (content == null) {
                        respond(exchange, 404);
                    } else {
                        send(exchange, 200, content);
                    }
                }
                case "HEAD" -> respond(exchange, files.containsKey(path) || collections.contains(path) ? 200 : 404);
                case "DELETE" -> respond(exchange, files.remove(path) != null ? 204 : 404);
                case "MKCOL" -> {
                    if (files.containsKey(path) || collections.contains(path)) {
                        respond(exchange, 405);
                    } else if (!collections.contains(parent(path))) {
                        respond(exchange, 409);
                    } else {
                        collections.add(path);
                        respond(exchange, 201);
                    }
                }
                case "MOVE" -> {
                    String target = URI.create(exchange.getRequestHeaders().getFirst("Destination")).getPath();
                    if (!files.containsKey(path)) {
                        respond(exchange, 404);
                    } else if (!collections.contains(parent(target))) {
                        respond(exchange, 409);
                    } else {
                        files.put(target, files.remove(path));
                        respond(exchange, 201);
                    }
                }
                case "PROPFIND" -> send(exchange, 207, listing(path));
                default -> respond(exchange, 405);
            }
        }
    }

    private byte[] listing(String path) {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\">");
        appendEntry(xml, path + "/", true);
        files.keySet().stream().filter(f -> parent(f).equals(path)).forEach(f -> appendEntry(xml, f, false));
        collections.stream().filter(c -> parent(c).equals(path)).forEach(c -> appendEntry(xml, c + "/", true));
        return xml.append("</D:multistatus>").toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void appendEntry(StringBuilder xml, String href, boolean collection) {
        xml.append("<D:response><D:href>").append(href).append("</D:href><D:propstat><D:prop><D:resourcetype>")
                .append(collection ? "<D:collection/>" : "")
                .append("</D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>");
    }

    private static String parent(String path) {
        return path.substring(0, Math.max(path.lastIndexOf('/'), 0));
    }

    private static void respond(HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
    }

    private static void send(HttpExchange exchange, int status, byte[] content) throws IOException {
        exchange.sendResponseHeaders(status, content.length == 0 ? -1 : content.length);
        if (content.length > 0) {
            exchange.getResponseBody().write(content);
        }
    }
}
