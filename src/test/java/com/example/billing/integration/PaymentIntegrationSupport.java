package com.example.billing.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.BillingApplication;
import com.example.billing.testsupport.GatewayStub;
import com.example.billing.testsupport.MutableClock;
import com.example.billing.testsupport.RecordingPaymentGateway;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Running service on a random port with its own in-memory database, an {@link GatewayStub} as the payment gateway,
 * and a test clock at T0. Payment tables are emptied before every test; after every test no gateway call may have
 * happened inside a database transaction.
 */
@Tag("no-mutate")
@SpringBootTest(classes = {BillingApplication.class, PaymentTestBeans.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
abstract class PaymentIntegrationSupport {

    static final Instant T0 = Instant.parse("2027-03-10T12:00:00Z");
    static final long T0_EPOCH_SECONDS = 1_804_680_000L;
    static final String SECRET = "local-dev-secret";
    static final JsonMapper JSON = JsonMapper.builder().build();

    private static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @Value("${local.server.port}")
    int port;

    @Autowired
    MutableClock clock;

    @Autowired
    RecordingPaymentGateway gatewayCalls;

    @Autowired
    JdbcClient jdbc;

    protected abstract GatewayStub stub();

    /**
     * Properties shared by the payment contexts: own database, stub address, short backoff, no background reconciliation
     * during a test unless a class asks for it.
     */
    static void register(DynamicPropertyRegistry registry, GatewayStub stub, String database) {
        registry.add("spring.datasource.url", () -> "jdbc:h2:mem:" + database
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1");
        registry.add("billing.gateway.base-url", stub::baseUrl);
        registry.add("billing.gateway.initial-backoff", () -> "PT0.01S");
        registry.add("billing.payments.reconcile-interval", () -> "PT1H");
    }

    @BeforeEach
    void resetPaymentState() {
        clock.set(T0);
        stub().reset();
        gatewayCalls.reset();
        for (String table : List.of("refunds", "payments", "outbox_events", "payment_gateway_events")) {
            jdbc.sql("DELETE FROM " + table).update();
        }
    }

    @AfterEach
    void gatewayIsNeverCalledInsideTransaction() {
        assertEquals(List.of(), gatewayCalls.callsInsideTransaction());
    }

    // ---- example data -------------------------------------------------------------------------------------------

    record InvoiceRef(String id, String accountId, String subscriptionId) {
    }

    /**
     * Plan {@code PAY_M} × 2 seats from 2027-03-01 for a new organization: an {@code OPEN} invoice of 120.50.
     */
    InvoiceRef openInvoice() {
        Response plan = post("/api/plans", "{\"code\":\"PAY_M\",\"name\":\"Pay monthly\",\"tier\":\"GROWTH\","
                + "\"cycle\":\"MONTHLY\",\"basePrice\":\"60.25\",\"includedUnits\":100,\"overageUnitPrice\":\"0.10\"}");
        assertTrue(plan.status() == 201 || plan.status() == 409, plan.body());
        Response account = post("/api/accounts", "{\"externalRef\":\"org-" + UUID.randomUUID().toString().substring(0, 12)
                + "\",\"name\":\"Org A\"}");
        assertEquals(201, account.status(), account.body());
        String accountId = account.text("id");
        Response subscription = post("/api/subscriptions", "{\"accountId\":\"" + accountId
                + "\",\"planCode\":\"PAY_M\",\"seats\":2,\"startDate\":\"2027-03-01\"}");
        assertEquals(201, subscription.status(), subscription.body());
        JsonNode invoice = subscription.json().get("initialInvoice");
        assertEquals("120.50", invoice.get("total").asString());
        assertEquals("OPEN", invoice.get("status").asString());
        return new InvoiceRef(invoice.get("id").asString(), accountId,
                subscription.json().get("subscription").get("id").asString());
    }

    Response pay(String invoiceId, String key) {
        return post("/api/invoices/" + invoiceId + "/payments", "{\"idempotencyKey\":\"" + key + "\"}");
    }

    Response refund(String paymentId, String key, String amount) {
        return post("/api/payments/" + paymentId + "/refunds",
                "{\"idempotencyKey\":\"" + key + "\",\"amount\":\"" + amount + "\"}");
    }

    Response reconcile() {
        return post("/api/payments/reconcile", "");
    }

    /**
     * A {@code SUCCEEDED} payment of 120.50 with charge {@code ch_1} (default stub answer).
     */
    String succeededPayment(InvoiceRef invoice) {
        Response paid = pay(invoice.id(), "pay-1");
        assertEquals(201, paid.status(), paid.body());
        assertEquals("SUCCEEDED", paid.text("status"));
        return paid.text("id");
    }

    /**
     * A {@code PENDING} payment created at the current clock after the gateway answered {@code 201 PENDING}.
     */
    String pendingPayment(InvoiceRef invoice) {
        stub().script(GatewayStub.CHARGE, GatewayStub.Reply.of(201,
                "{\"chargeId\":\"ch_2\",\"status\":\"PENDING\",\"declineCode\":null}"));
        Response pending = pay(invoice.id(), "pay-1");
        assertEquals(202, pending.status(), pending.body());
        return pending.text("id");
    }

    /**
     * A {@code PENDING} payment without charge id after every attempt failed with {@code 503}.
     */
    String exhaustedPayment(InvoiceRef invoice) {
        stub().script(GatewayStub.CHARGE, GatewayStub.Reply.status(503), GatewayStub.Reply.status(503),
                GatewayStub.Reply.status(503));
        Response pending = pay(invoice.id(), "pay-stuck");
        assertEquals(202, pending.status(), pending.body());
        assertEquals(3, pending.json().get("attempts").asInt());
        return pending.text("id");
    }

    // ---- webhook ------------------------------------------------------------------------------------------------

    static String chargeEvent(String eventId, String type, String chargeId, String paymentId, String occurredAt,
            String declineCode) {
        return "{\"eventId\":\"" + eventId + "\",\"type\":\"" + type + "\",\"chargeId\":\"" + chargeId
                + "\",\"merchantReference\":\"" + paymentId + "\",\"occurredAt\":\"" + occurredAt
                + "\",\"declineCode\":" + (declineCode == null ? "null" : "\"" + declineCode + "\"") + "}";
    }

    static String signature(String secret, String timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    static String signatureHeader(long t, String body) {
        return "t=" + t + ",v1=" + signature(SECRET, Long.toString(t), body.getBytes(StandardCharsets.UTF_8));
    }

    Response webhook(String body) {
        return webhook(body, signatureHeader(clock.instant().getEpochSecond(), body));
    }

    Response webhook(String body, String signatureHeader) {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri("/api/payment-gateway/webhooks"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (signatureHeader != null) {
            request.header("Gateway-Signature", signatureHeader);
        }
        return send(request.build());
    }

    // ---- storage --------------------------------------------------------------------------------------------------

    record OutboxRow(String id, long seq, String aggregateType, String aggregateId, String eventType, JsonNode payload,
            Instant createdAt, Instant publishedAt) {
    }

    List<OutboxRow> outbox() {
        return jdbc.sql("SELECT id, seq, aggregate_type, aggregate_id, event_type, payload, created_at, published_at "
                        + "FROM outbox_events ORDER BY seq")
                .query((rs, n) -> new OutboxRow(rs.getString("id"), rs.getLong("seq"), rs.getString("aggregate_type"),
                        rs.getString("aggregate_id"), rs.getString("event_type"), JSON.readTree(rs.getString("payload")),
                        instant(rs.getObject("created_at", OffsetDateTime.class)),
                        instant(rs.getObject("published_at", OffsetDateTime.class))))
                .list();
    }

    List<OutboxRow> outbox(String aggregateId) {
        return outbox().stream().filter(row -> row.aggregateId().equals(aggregateId)).toList();
    }

    long count(String sql, Object... params) {
        JdbcClient.StatementSpec spec = jdbc.sql(sql);
        for (Object param : params) {
            spec = spec.param(param);
        }
        return spec.query(Long.class).single();
    }

    List<String> auditTypes(String entityType, String entityId) {
        Response audit = get("/api/audit-events?entityType=" + entityType + "&entityId=" + entityId);
        assertEquals(200, audit.status());
        List<String> types = new ArrayList<>();
        audit.json().forEach(event -> types.add(event.get("eventType").asString()));
        return types;
    }

    JsonNode payment(String paymentId) {
        Response reply = get("/api/payments/" + paymentId);
        assertEquals(200, reply.status(), reply.body());
        return reply.json();
    }

    JsonNode invoice(String invoiceId) {
        Response reply = get("/api/invoices/" + invoiceId);
        assertEquals(200, reply.status(), reply.body());
        return reply.json();
    }

    private static Instant instant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    // ---- HTTP -----------------------------------------------------------------------------------------------------

    record Response(int status, String body, JsonNode json, Duration elapsed) {

        String text(String field) {
            JsonNode value = json.get(field);
            return value == null || value.isNull() ? null : value.asString();
        }

        boolean isServerError() {
            return status >= 500;
        }
    }

    Response get(String path) {
        return send(HttpRequest.newBuilder(uri(path)).GET().build());
    }

    Response post(String path, String jsonBody) {
        return send(HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build());
    }

    URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    Response send(HttpRequest request) {
        long started = System.nanoTime();
        try {
            HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
            JsonNode json = response.body().isBlank() ? null : JSON.readTree(response.body());
            return new Response(response.statusCode(), response.body(), json, elapsed);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    /**
     * Starts all tasks at once on their own threads and waits for every reply.
     */
    static List<Response> concurrently(List<Callable<Response>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Response>> futures = new ArrayList<>();
            for (Callable<Response> task : tasks) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            List<Response> replies = new ArrayList<>();
            for (Future<Response> future : futures) {
                replies.add(future.get(60, TimeUnit.SECONDS));
            }
            return replies;
        } finally {
            pool.shutdownNow();
        }
    }
}
