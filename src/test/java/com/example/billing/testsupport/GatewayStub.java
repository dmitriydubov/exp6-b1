package com.example.billing.testsupport;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * HTTP stub of the payment gateway on {@link HttpServer} with a free port. Each route answers from its script first,
 * then with its default reply; every request is recorded with headers and body.
 */
public final class GatewayStub implements AutoCloseable {

    public static final String CHARGE = "POST /v1/charges";
    public static final String REFUND = "POST /v1/refunds";
    public static final String CHARGE_STATUS = "GET /v1/charges";
    public static final String REFUND_STATUS = "GET /v1/refunds";

    public static final String CHARGE_SUCCEEDED = "{\"chargeId\":\"ch_1\",\"status\":\"SUCCEEDED\",\"declineCode\":null}";
    public static final String REFUND_SUCCEEDED = "{\"refundId\":\"re_1\",\"status\":\"SUCCEEDED\"}";

    /**
     * Recorded request; header names are lower-case.
     */
    public record Request(String route, String query, Map<String, String> headers, String body) {

        public String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    /**
     * Scripted answer: optional delay, optional latch to hold the answer until the test releases it.
     */
    public record Reply(int status, String body, Duration delay, CountDownLatch release) {

        public static Reply of(int status, String body) {
            return new Reply(status, body, Duration.ZERO, null);
        }

        public static Reply status(int status) {
            return new Reply(status, "", Duration.ZERO, null);
        }

        public Reply delayed(Duration pause) {
            return new Reply(status, body, pause, release);
        }

        public Reply heldUntil(CountDownLatch latch) {
            return new Reply(status, body, delay, latch);
        }
    }

    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private final Map<String, Deque<Reply>> scripts = new ConcurrentHashMap<>();
    private final Map<String, Reply> defaults = new ConcurrentHashMap<>();

    private GatewayStub() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        reset();
        server.start();
    }

    public static GatewayStub start() {
        return new GatewayStub();
    }

    /**
     * Base URL of a port that was free a moment ago and has no listener: connections are refused.
     */
    public static String closedPortUrl() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return "http://127.0.0.1:" + socket.getLocalPort();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public void reset() {
        requests.clear();
        scripts.clear();
        defaults.put(CHARGE, Reply.of(201, CHARGE_SUCCEEDED));
        defaults.put(REFUND, Reply.of(201, REFUND_SUCCEEDED));
        defaults.put(CHARGE_STATUS, Reply.status(404));
        defaults.put(REFUND_STATUS, Reply.status(404));
    }

    public GatewayStub script(String route, Reply... replies) {
        Deque<Reply> queue = scripts.computeIfAbsent(route, key -> new ArrayDeque<>());
        synchronized (queue) {
            queue.addAll(List.of(replies));
        }
        return this;
    }

    public GatewayStub always(String route, Reply reply) {
        defaults.put(route, reply);
        return this;
    }

    public List<Request> requests(String route) {
        return requests.stream().filter(r -> r.route().equals(route)).toList();
    }

    public List<Request> requests() {
        return List.copyOf(requests);
    }

    /**
     * Waits until the route received {@code count} requests.
     */
    public void awaitRequests(String route, int count, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (requests(route).size() < count) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("expected " + count + " requests to " + route + ", got " + requests(route).size());
            }
            Thread.sleep(5);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String route = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath();
            String body;
            try (InputStream in = exchange.getRequestBody()) {
                body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            Map<String, String> headers = new ConcurrentHashMap<>();
            exchange.getRequestHeaders().forEach((name, values) ->
                    headers.put(name.toLowerCase(Locale.ROOT), String.join(",", values)));
            requests.add(new Request(route, exchange.getRequestURI().getRawQuery(), Map.copyOf(headers), body));
            Reply reply = nextReply(route);
            await(reply);
            byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(reply.status(), bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            }
        } catch (IOException ex) {
            // The client gave up (read timeout); nothing to answer.
        }
    }

    private Reply nextReply(String route) {
        Deque<Reply> queue = scripts.get(route);
        if (queue != null) {
            synchronized (queue) {
                Reply scripted = queue.poll();
                if (scripted != null) {
                    return scripted;
                }
            }
        }
        return defaults.getOrDefault(route, Reply.status(404));
    }

    private static void await(Reply reply) {
        try {
            if (reply.release() != null) {
                reply.release().await(30, TimeUnit.SECONDS);
            }
            if (!reply.delay().isZero()) {
                Thread.sleep(reply.delay());
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
