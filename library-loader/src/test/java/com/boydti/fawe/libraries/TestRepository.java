package com.boydti.fawe.libraries;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Stands in for Maven Central. All tests here keep to Java 8, so that they also run on it. */
final class TestRepository implements AutoCloseable {

    final List<String> requests = new CopyOnWriteArrayList<>();
    final List<String> userAgents = new CopyOnWriteArrayList<>();
    private final Map<String, HttpHandler> answers = new ConcurrentHashMap<>();
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private final HttpServer server;

    TestRepository() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(threads);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath().substring(1);
            requests.add(path);
            userAgents.add(String.valueOf(exchange.getRequestHeaders().getFirst("User-Agent")));
            try {
                answers.getOrDefault(path, other -> other.sendResponseHeaders(404, -1)).handle(exchange);
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    /** Offers the file, as Maven Central would. */
    Library put(String coordinates, byte[] content) {
        Library library = library(coordinates, content);
        answer(library, exchange -> {
            exchange.sendResponseHeaders(200, content.length);
            exchange.getResponseBody().write(content);
        });
        return library;
    }

    void answer(Library library, HttpHandler handler) {
        answers.put(library.path(), handler);
    }

    static Library library(String coordinates, byte[] content) {
        return new Library(coordinates, LibraryStore.sha256(content), content.length, Library.Use.CLASS_PATH, null, null);
    }

    static String repeat(String text, int times) {
        StringBuilder all = new StringBuilder();
        for (int i = 0; i < times; i++) {
            all.append(text);
        }
        return all.toString();
    }

    static byte[] read(InputStream input) throws IOException {
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        for (int next; (next = input.read()) != -1; ) {
            content.write(next);
        }
        return content.toByteArray();
    }

    @Override
    public void close() {
        server.stop(0);
        threads.shutdownNow();
    }
}
