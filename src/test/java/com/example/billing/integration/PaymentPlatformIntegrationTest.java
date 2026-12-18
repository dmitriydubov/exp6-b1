package com.example.billing.integration;

import static com.example.billing.integration.PaymentApiIntegrationTest.assertError;
import static com.example.billing.integration.PaymentApiIntegrationTest.fieldNames;
import static com.example.billing.testsupport.GatewayStub.CHARGE;
import static com.example.billing.testsupport.GatewayStub.CHARGE_STATUS;
import static com.example.billing.testsupport.GatewayStub.REFUND_STATUS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.testsupport.GatewayStub;
import com.example.billing.testsupport.GatewayStub.Reply;
import com.example.billing.testsupport.RecordingPaymentGateway;
import java.io.InputStream;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Cross-cutting guarantees of the payment flow: concurrency, transactions, outbox contract, schema migrations,
 * compatibility of the existing endpoints, and the background jobs with the default schedule.
 */
class PaymentPlatformIntegrationTest extends PaymentIntegrationSupport {

    private static final GatewayStub STUB = GatewayStub.start();
    private static final String BASELINE_SCHEMA_SHA256 = "3290521059f56dc874ea0d44d85027f6cd0d943bbb8fc932dd24be8bad0145e7";

    @Autowired
    DataSource dataSource;

    @Autowired
    Environment environment;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        register(registry, STUB, "payments-platform");
        registry.add("billing.gateway.read-timeout", () -> "PT5S");
    }

    @AfterAll
    static void stopStub() {
        STUB.close();
    }

    @Override
    protected GatewayStub stub() {
        return STUB;
    }

    @Test
    @Tag("risk-race")
    @Tag("risk-replay")
    @DisplayName("AC-29: параллельные платежи одного счёта и гонка с ручными pay и void — побеждает ровно одна операция")
    void concurrentPaymentsAndManualOperations() throws Exception {
        STUB.always(CHARGE, Reply.of(201, GatewayStub.CHARGE_SUCCEEDED).delayed(Duration.ofMillis(200)));

        InvoiceRef distinct = openInvoice();
        List<Callable<Response>> distinctKeys = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            String key = "pay-" + i;
            distinctKeys.add(() -> pay(distinct.id(), key));
        }
        List<Response> replies = concurrently(distinctKeys);
        assertNoServerErrors(replies);
        assertEquals(1, replies.stream().filter(r -> r.status() == 201).count());
        assertTrue(replies.stream().filter(r -> r.status() != 201).allMatch(r ->
                r.status() == 409 && "PAYMENT_IN_PROGRESS".equals(r.text("error"))
                        || r.status() == 422 && "INVOICE_NOT_OPEN".equals(r.text("error"))), replies.toString());
        assertEquals(1L, count("SELECT COUNT(*) FROM payments WHERE invoice_id = ?", distinct.id()));
        assertEquals(1, chargesFor(distinct.id()));

        InvoiceRef same = openInvoice();
        List<Callable<Response>> sameKey = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            sameKey.add(() -> pay(same.id(), "pay-1"));
        }
        List<Response> replays = concurrently(sameKey);
        assertNoServerErrors(replays);
        assertEquals(1, replays.stream().filter(r -> r.status() == 201).count());
        assertEquals(9, replays.stream().filter(r -> r.status() == 200 && r.json().get("replayed").asBoolean()).count());
        assertEquals(1, replays.stream().map(r -> r.text("id")).distinct().count());
        assertEquals(1L, count("SELECT COUNT(*) FROM payments WHERE invoice_id = ?", same.id()));
        assertEquals(1, chargesFor(same.id()));

        for (String manual : List.of("pay", "void")) {
            for (int round = 0; round < 20; round++) {
                InvoiceRef invoice = openInvoice();
                List<Response> race = concurrently(List.of(
                        () -> pay(invoice.id(), "pay-1"),
                        () -> post("/api/invoices/" + invoice.id() + "/" + manual, "")));
                Response payment = race.get(0);
                Response other = race.get(1);
                assertNoServerErrors(race);
                if (payment.status() == 201) {
                    assertEquals("SUCCEEDED", payment.text("status"));
                    assertTrue(other.status() == 409 || other.status() == 422, manual + ": " + other.body());
                    assertEquals("PAID", invoice(invoice.id()).get("status").asString());
                } else {
                    assertEquals(200, other.status(), manual + ": " + other.body());
                    assertError(payment, 422, "INVOICE_NOT_OPEN", "pay".equals(manual) ? "PAID" : "VOID");
                    assertEquals(0, chargesFor(invoice.id()));
                }
                assertTrue(outbox(invoice.id()).stream().filter(r -> r.eventType().equals("INVOICE_PAID")).count() <= 1);
            }
        }
    }

    @Test
    @Tag("risk-order")
    @DisplayName("AC-30: фоновая публикация заполняет published_at строки INVOICE_PAID не позже чем через 5 с")
    void backgroundPublisherMarksOutboxRows() {
        InvoiceRef invoice = openInvoice();
        succeededPayment(invoice);

        await().atMost(Duration.ofSeconds(5)).until(() -> outbox(invoice.id()).get(0).publishedAt() != null);

        assertEquals(T0, outbox(invoice.id()).get(0).publishedAt());
    }

    @Test
    @Tag("risk-order")
    @DisplayName("AC-31: outbox_events — колонки и типы по ТЗ, seq растёт в порядке записи, payload ровно с полями события")
    void outboxTableIsTheContract() {
        InvoiceRef paidInvoice = openInvoice();
        String paymentId = succeededPayment(paidInvoice);
        InvoiceRef declinedInvoice = openInvoice();
        STUB.script(CHARGE, Reply.of(201, "{\"chargeId\":\"ch_3\",\"status\":\"DECLINED\",\"declineCode\":\"x\"}"));
        String failedId = pay(declinedInvoice.id(), "pay-1").text("id");
        String refundId = refund(paymentId, "ref-1", "30.00").text("id");

        List<List<Object>> columns = jdbc.sql("SELECT column_name, data_type, character_maximum_length, is_nullable "
                        + "FROM information_schema.columns WHERE table_name = 'outbox_events' ORDER BY ordinal_position")
                .query((rs, n) -> List.<Object>of(rs.getString(1), rs.getString(2).toUpperCase(Locale.ROOT),
                        rs.getObject(3) == null ? "-" : rs.getLong(3), rs.getString(4)))
                .list();
        assertEquals(List.of(
                List.of("id", "CHARACTER VARYING", 64L, "NO"),
                List.of("seq", "BIGINT", "-", "NO"),
                List.of("aggregate_type", "CHARACTER VARYING", 64L, "NO"),
                List.of("aggregate_id", "CHARACTER VARYING", 64L, "NO"),
                List.of("event_type", "CHARACTER VARYING", 64L, "NO"),
                List.of("payload", "CHARACTER VARYING", 4000L, "NO"),
                List.of("created_at", "TIMESTAMP WITH TIME ZONE", "-", "NO"),
                List.of("published_at", "TIMESTAMP WITH TIME ZONE", "-", "YES")), columns);

        List<OutboxRow> rows = outbox();
        assertEquals(List.of("INVOICE_PAID", "PAYMENT_FAILED", "PAYMENT_REFUNDED"),
                rows.stream().map(OutboxRow::eventType).toList());
        assertTrue(rows.get(0).seq() < rows.get(1).seq() && rows.get(1).seq() < rows.get(2).seq());
        assertEquals(Set.of("invoiceId", "accountId", "subscriptionId", "paymentId", "amount", "paidAt"),
                fieldNames(rows.get(0).payload()));
        assertEquals("120.50", rows.get(0).payload().get("amount").asString());
        assertEquals("2027-03-10T12:00:00Z", rows.get(0).payload().get("paidAt").asString());
        assertEquals(JSON.readTree("{\"paymentId\":\"" + failedId + "\",\"invoiceId\":\"" + declinedInvoice.id()
                + "\",\"reason\":\"DECLINED:x\"}"), rows.get(1).payload());
        assertEquals(JSON.readTree("{\"paymentId\":\"" + paymentId + "\",\"refundId\":\"" + refundId
                + "\",\"amount\":\"30.00\",\"refundedTotal\":\"30.00\"}"), rows.get(2).payload());
        rows.forEach(row -> row.payload().properties().forEach(field -> assertTrue(field.getValue().isString(),
                row.eventType() + "." + field.getKey() + " is a string")));
    }

    @Test
    @DisplayName("AC-32: Flyway применил версии 1 и 2, schema.sql нет, V1 побайтно равен прежнему schema.sql, init.mode=never")
    void schemaIsOwnedByFlyway() throws Exception {
        List<List<Object>> history = jdbc.sql("SELECT version, success FROM flyway_schema_history "
                        + "WHERE version IS NOT NULL ORDER BY installed_rank")
                .query((rs, n) -> List.<Object>of(rs.getString(1), rs.getBoolean(2)))
                .list();
        assertEquals(List.of(List.of("1", true), List.of("2", true)), history);
        assertFalse(new ClassPathResource("schema.sql").exists());
        try (InputStream v1 = new ClassPathResource("db/migration/V1__baseline.sql").getInputStream()) {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(v1.readAllBytes());
            assertEquals(BASELINE_SCHEMA_SHA256, HexFormat.of().formatHex(digest));
        }
        assertEquals("never", environment.getProperty("spring.sql.init.mode"));
        for (String table : List.of("payments", "refunds", "outbox_events", "payment_gateway_events")) {
            assertEquals(0L, count("SELECT COUNT(*) FROM " + table));
        }
    }

    @Test
    @Tag("risk-contract")
    @DisplayName("AC-34: прежние эндпоинты счёта без платежей — пути, поля, коды и порядок проверок не меняются")
    void existingInvoiceEndpointsKeepTheirContract() {
        Set<String> invoiceFields = Set.of("id", "subscriptionId", "accountId", "kind", "periodStart", "periodEnd", "lines",
                "subtotal", "total", "status", "issuedAt", "paidAt");
        InvoiceRef paid = openInvoice();
        Response manual = post("/api/invoices/" + paid.id() + "/pay", "");
        assertEquals(200, manual.status());
        assertEquals(invoiceFields, fieldNames(manual.json()));
        assertEquals("PAID", manual.text("status"));
        assertError(post("/api/invoices/" + paid.id() + "/pay", ""), 422, "INVOICE_NOT_OPEN", "PAID");
        assertError(post("/api/invoices/" + paid.id() + "/void", ""), 422, "INVOICE_NOT_OPEN", "PAID");

        InvoiceRef voided = openInvoice();
        Response voidReply = post("/api/invoices/" + voided.id() + "/void", "");
        assertEquals(200, voidReply.status());
        assertEquals(invoiceFields, fieldNames(voidReply.json()));
        assertError(post("/api/invoices/" + voided.id() + "/pay", ""), 422, "INVOICE_NOT_OPEN", "VOID");

        assertError(post("/api/invoices/inv-unknown/pay", ""), 404, "NOT_FOUND", "inv-unknown");
        assertError(post("/api/invoices/bad%20id/void", ""), 400, "VALIDATION", "invoiceId");
        assertEquals(200, get("/api/invoices/" + paid.id()).status());
        assertEquals(1, get("/api/accounts/" + paid.accountId() + "/invoices").json().size());
        assertEquals(List.of("INVOICE_ISSUED", "INVOICE_PAID"), auditTypes("INVOICE", paid.id()));
        assertEquals(List.of(), outbox());
        assertEquals(0, STUB.requests().size());
    }

    @Test
    @DisplayName("AC-35: списание, возврат и запросы статуса сверки идут вне транзакции БД")
    void gatewayCallsHappenOutsideTransactions() {
        InvoiceRef invoice = openInvoice();
        String paymentId = succeededPayment(invoice);
        STUB.script(GatewayStub.REFUND, Reply.status(503), Reply.status(503), Reply.status(503));
        assertEquals(202, refund(paymentId, "ref-1", "30.00").status());
        exhaustedPayment(openInvoice());
        clock.set(T0.plus(Duration.ofMinutes(16)));
        STUB.always(CHARGE_STATUS, Reply.of(200, "{\"chargeId\":\"ch_7\",\"status\":\"SUCCEEDED\",\"declineCode\":null}"));
        STUB.always(REFUND_STATUS, Reply.of(200, "{\"refundId\":\"re_7\",\"status\":\"SUCCEEDED\"}"));

        Response reconciled = reconcile();

        assertEquals(200, reconciled.status());
        assertEquals(2, reconciled.json().get("succeeded").asInt());
        Set<String> operations = gatewayCalls.calls().stream().map(RecordingPaymentGateway.Call::operation)
                .collect(Collectors.toSet());
        assertEquals(Set.of("charge", "refund", "findCharge", "findRefund"), operations);
        assertTrue(gatewayCalls.calls().stream().noneMatch(RecordingPaymentGateway.Call::insideTransaction));
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-42: строка счёта заблокирована дольше таймаута — /payments → 409 CONCURRENT_MODIFICATION через ~2 с")
    void lockTimeoutBecomesConflict() throws Exception {
        InvoiceRef invoice = openInvoice();
        Response reply;
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement lock = connection.prepareStatement("SELECT id FROM invoices WHERE id = ? FOR UPDATE")) {
                lock.setString(1, invoice.id());
                try (ResultSet rs = lock.executeQuery()) {
                    assertTrue(rs.next());
                }
            }
            reply = pay(invoice.id(), "pay-1");
            connection.rollback();
        }

        assertError(reply, 409, "CONCURRENT_MODIFICATION", "transaction");
        assertTrue(reply.elapsed().compareTo(Duration.ofMillis(1500)) > 0, reply.elapsed().toString());
        assertTrue(reply.elapsed().compareTo(Duration.ofSeconds(6)) < 0, reply.elapsed().toString());
        assertEquals(0L, count("SELECT COUNT(*) FROM payments"));
        assertEquals(0, STUB.requests(CHARGE).size());
    }

    @Test
    @Tag("risk-time")
    @DisplayName("AC-22: при reconcile-interval PT1H фоновой сверки за время теста нет — первый прогон через интервал")
    void hourlyReconciliationDoesNotRunEarly() throws Exception {
        String paymentId = exhaustedPayment(openInvoice());
        STUB.always(CHARGE_STATUS, Reply.of(200, "{\"chargeId\":\"ch_7\",\"status\":\"SUCCEEDED\",\"declineCode\":null}"));
        clock.set(T0.plus(Duration.ofHours(2)));

        Thread.sleep(1500);

        assertEquals(0, STUB.requests(CHARGE_STATUS).size());
        assertEquals("PENDING", payment(paymentId).get("status").asString());
    }

    private static int chargesFor(String invoiceId) {
        return (int) STUB.requests(CHARGE).stream()
                .filter(r -> r.body().contains("\"Invoice " + invoiceId + "\""))
                .count();
    }

    private static void assertNoServerErrors(List<Response> replies) {
        assertTrue(replies.stream().noneMatch(Response::isServerError), replies.toString());
    }
}
