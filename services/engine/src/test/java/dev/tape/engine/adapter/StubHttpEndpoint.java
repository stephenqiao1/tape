package dev.tape.engine.adapter;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A one-request HTTP endpoint the provider adapters can actually be pointed at.
 *
 * <p>The JDK's own server, so no dependency, and a real socket, so the adapters exercise the parts
 * a mocked {@code HttpClient} would skip -- the headers they set, the bytes they serialise, and
 * how they read a body back. Those are exactly the parts most likely to be wrong, since the wire
 * shapes come from a vendor's documentation rather than from a compiler.
 *
 * <p>Bound to an ephemeral port on loopback, so tests can run in parallel and on any machine.
 */
final class StubHttpEndpoint implements AutoCloseable {

    private final HttpServer server;
    private final Map<String, String> requestHeaders = new HashMap<>();
    private volatile String requestBody = "";

    private StubHttpEndpoint(HttpServer server) {
        this.server = server;
    }

    /** Answers every request with this status and body. */
    static StubHttpEndpoint responding(int status, String body) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            StubHttpEndpoint endpoint = new StubHttpEndpoint(server);
            server.createContext("/", exchange -> endpoint.handle(exchange, status, body));
            server.start();
            return endpoint;
        } catch (IOException e) {
            throw new UncheckedIOException("could not start the stub endpoint", e);
        }
    }

    private void handle(HttpExchange exchange, int status, String body) throws IOException {
        try (exchange) {
            requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            exchange.getRequestHeaders().forEach((name, values) -> {
                if (!values.isEmpty()) {
                    // Header names arrive canonicalised; lower-cased so assertions do not depend
                    // on which casing the JDK chose.
                    requestHeaders.put(name.toLowerCase(java.util.Locale.ROOT), values.get(0));
                }
            });
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("content-type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/endpoint";
    }

    String requestBody() {
        return requestBody;
    }

    String header(String name) {
        return requestHeaders.getOrDefault(name.toLowerCase(java.util.Locale.ROOT), "");
    }

    @Override
    public void close() {
        server.stop(0);
    }

    /** A clock that advances a fixed amount per reading, so latency is asserted rather than timed. */
    static final class SteppingClock implements dev.tape.engine.port.Clock {

        private final long stepNanos;
        private final List<Long> readings = new java.util.ArrayList<>();
        private long now;

        SteppingClock(long stepNanos) {
            this.stepNanos = stepNanos;
        }

        @Override
        public long nanoTime() {
            readings.add(now);
            long reading = now;
            now += stepNanos;
            return reading;
        }
    }
}
