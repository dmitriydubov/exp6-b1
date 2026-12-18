package com.example.billing.integration;

import static com.example.billing.testsupport.GatewayStub.CHARGE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.testsupport.GatewayStub;
import com.example.billing.testsupport.GatewayStub.Reply;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * Paying invoices through the gateway over HTTP: outcomes, retries, idempotency, refusals, reads, manual operations.
 */
class PaymentApiIntegrationTest extends PaymentIntegrationSupport {

    private static final GatewayStub STUB = GatewayStub.start();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        register(registry, STUB, "payments-api");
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
    @DisplayName("AC-1: 201 SUCCEEDED — представление платежа, запрос к шлюзу, счёт PAID, outbox INVOICE_PAID и аудит")
    void paysInvoiceThroughGateway() {
        InvoiceRef invoice = openInvoice();

        Response paid = pay(invoice.id(), "pay-1");

        assertEquals(201, paid.status(), paid.body());
        JsonNode view = paid.json();
        String paymentId = view.get("id").asString();
        assertEquals(Set.of("id", "invoiceId", "accountId", "amount", "refundedAmount", "status", "chargeId",
                "failureReason", "attempts", "createdAt", "updatedAt", "replayed"), fieldNames(view));
        assertEquals(JSON.readTree("{\"id\":\"" + paymentId + "\",\"invoiceId\":\"" + invoice.id() + "\",\"accountId\":\""
                + invoice.accountId() + "\",\"amount\":\"120.50\",\"refundedAmount\":\"0.00\",\"status\":\"SUCCEEDED\","
                + "\"chargeId\":\"ch_1\",\"failureReason\":null,\"attempts\":1,\"createdAt\":\"2027-03-10T12:00:00Z\","
                + "\"updatedAt\":\"2027-03-10T12:00:00Z\",\"replayed\":false}"), view);

        List<GatewayStub.Request> charges = STUB.requests(CHARGE);
        assertEquals(1, charges.size());
        assertTrue(charges.get(0).header("Content-Type").startsWith("application/json"));
        assertEquals(paymentId, charges.get(0).header("Idempotency-Key"));
        assertEquals(JSON.readTree("{\"merchantReference\":\"" + paymentId + "\",\"amount\":\"120.50\",\"currency\":\"USD\","
                + "\"description\":\"Invoice " + invoice.id() + "\"}"), JSON.readTree(charges.get(0).body()));

        JsonNode paidInvoice = invoice(invoice.id());
        assertEquals("PAID", paidInvoice.get("status").asString());
        assertEquals("2027-03-10T12:00:00Z", paidInvoice.get("paidAt").asString());

        List<OutboxRow> rows = outbox();
        assertEquals(1, rows.size());
        OutboxRow row = rows.get(0);
        assertEquals(List.of("INVOICE", invoice.id(), "INVOICE_PAID"),
                List.of(row.aggregateType(), row.aggregateId(), row.eventType()));
        assertEquals(JSON.readTree("{\"invoiceId\":\"" + invoice.id() + "\",\"accountId\":\"" + invoice.accountId()
                + "\",\"subscriptionId\":\"" + invoice.subscriptionId() + "\",\"paymentId\":\"" + paymentId
                + "\",\"amount\":\"120.50\",\"paidAt\":\"2027-03-10T12:00:00Z\"}"), row.payload());
        assertEquals(T0, row.createdAt());

        assertEquals(List.of("PAYMENT_SUCCEEDED"), auditTypes("PAYMENT", paymentId));
        assertEquals(List.of("INVOICE_ISSUED", "INVOICE_PAID"), auditTypes("INVOICE", invoice.id()));
    }

    @Test
    @DisplayName("AC-3: 201 PENDING от шлюза — 202, chargeId сохранён, счёт OPEN, outbox и аудит без новых строк")
    void pendingChargeAnswersAccepted() {
        InvoiceRef invoice = openInvoice();
        STUB.script(CHARGE, Reply.of(201, "{\"chargeId\":\"ch_2\",\"status\":\"PENDING\",\"declineCode\":null}"));

        Response pending = pay(invoice.id(), "pay-1");

        assertEquals(202, pending.status(), pending.body());
        assertEquals("PENDING", pending.text("status"));
        assertEquals("ch_2", pending.text("chargeId"));
        assertEquals(1, pending.json().get("attempts").asInt());
        assertTrue(pending.json().get("failureReason").isNull());
        assertEquals("OPEN", invoice(invoice.id()).get("status").asString());
        assertEquals(List.of(), outbox());
        assertEquals(List.of(), auditTypes("PAYMENT", pending.text("id")));
        assertEquals(List.of("INVOICE_ISSUED"), auditTypes("INVOICE", invoice.id()));
    }

    @Test
    @DisplayName("AC-4: 201 DECLINED — FAILED, счёт OPEN, outbox PAYMENT_FAILED; null-код → DECLINED:; новый ключ — оплата")
    void declinedChargeCanBeRetriedWithNewKey() {
        InvoiceRef invoice = openInvoice();
        STUB.script(CHARGE, Reply.of(201,
                "{\"chargeId\":\"ch_3\",\"status\":\"DECLINED\",\"declineCode\":\"insufficient_funds\"}"));

        Response declined = pay(invoice.id(), "pay-1");

        assertEquals(201, declined.status(), declined.body());
        assertEquals("FAILED", declined.text("status"));
        assertEquals("DECLINED:insufficient_funds", declined.text("failureReason"));
        assertEquals("ch_3", declined.text("chargeId"));
        assertEquals(1, declined.json().get("attempts").asInt());
        JsonNode open = invoice(invoice.id());
        assertEquals("OPEN", open.get("status").asString());
        assertTrue(open.get("paidAt").isNull());
        OutboxRow failed = outbox().get(0);
        assertEquals(List.of("PAYMENT", declined.text("id"), "PAYMENT_FAILED"),
                List.of(failed.aggregateType(), failed.aggregateId(), failed.eventType()));
        assertEquals(JSON.readTree("{\"paymentId\":\"" + declined.text("id") + "\",\"invoiceId\":\"" + invoice.id()
                + "\",\"reason\":\"DECLINED:insufficient_funds\"}"), failed.payload());

        Response retried = pay(invoice.id(), "pay-2");
        assertEquals(201, retried.status());
        assertEquals("SUCCEEDED", retried.text("status"));

        InvoiceRef other = openInvoice();
        STUB.script(CHARGE, Reply.of(201, "{\"chargeId\":\"ch_4\",\"status\":\"DECLINED\",\"declineCode\":null}"));
        assertEquals("DECLINED:", pay(other.id(), "pay-1").text("failureReason"));
    }

    @Test
    @DisplayName("AC-5: 422 от шлюза — один вызов, FAILED GATEWAY_REJECTED:422, outbox PAYMENT_FAILED, счёт OPEN")
    void rejectedChargeIsNotRetried() {
        InvoiceRef invoice = openInvoice();
        STUB.always(CHARGE, Reply.of(422, "{\"error\":\"invalid\"}"));

        Response rejected = pay(invoice.id(), "pay-1");

        assertEquals(201, rejected.status());
        assertEquals(1, STUB.requests(CHARGE).size());
        assertEquals("FAILED", rejected.text("status"));
        assertEquals("GATEWAY_REJECTED:422", rejected.text("failureReason"));
        assertEquals(1, rejected.json().get("attempts").asInt());
        assertEquals("GATEWAY_REJECTED:422", outbox(rejected.text("id")).get(0).payload().get("reason").asString());
        assertEquals("OPEN", invoice(invoice.id()).get("status").asString());
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-6: 503, 429, затем 201 — три вызова с одним Idempotency-Key и телом, 201 SUCCEEDED, attempts 3")
    void retriesTransientErrorsWithSameKey() {
        InvoiceRef invoice = openInvoice();
        STUB.script(CHARGE, Reply.status(503), Reply.status(429));

        Response paid = pay(invoice.id(), "pay-1");

        assertEquals(201, paid.status(), paid.body());
        assertEquals("SUCCEEDED", paid.text("status"));
        assertEquals(3, paid.json().get("attempts").asInt());
        List<GatewayStub.Request> calls = STUB.requests(CHARGE);
        assertEquals(3, calls.size());
        assertEquals(1, calls.stream().map(c -> c.header("Idempotency-Key")).distinct().count());
        assertEquals(1, calls.stream().map(GatewayStub.Request::body).distinct().count());
        assertEquals(paid.text("id"), calls.get(0).header("Idempotency-Key"));
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-7: шлюз всегда 503 — ровно 3 вызова, 202 PENDING без chargeId и причины, счёт OPEN, outbox пуст")
    void unavailableGatewayLeavesPaymentPending() {
        InvoiceRef invoice = openInvoice();
        STUB.always(CHARGE, Reply.status(503));

        Response pending = pay(invoice.id(), "pay-1");

        assertEquals(202, pending.status(), pending.body());
        assertEquals(3, STUB.requests(CHARGE).size());
        assertEquals("PENDING", pending.text("status"));
        assertTrue(pending.json().get("chargeId").isNull());
        assertTrue(pending.json().get("failureReason").isNull());
        assertEquals(3, pending.json().get("attempts").asInt());
        assertEquals("OPEN", invoice(invoice.id()).get("status").asString());
        assertEquals(List.of(), outbox());

        STUB.always(CHARGE, Reply.status(500));
        InvoiceRef other = openInvoice();
        assertEquals(202, pay(other.id(), "pay-1").status());
        assertEquals(6, STUB.requests(CHARGE).size());
    }

    @Test
    @Tag("risk-race")
    @DisplayName("AC-9: пока вызов шлюза висит — платёж PENDING с attempts 0 виден, pay и pay-2 → 409, pay-1 → 200 replayed")
    void paymentIsVisibleAndGuardedWhileGatewayCallIsInFlight() throws Exception {
        InvoiceRef invoice = openInvoice();
        CountDownLatch release = new CountDownLatch(1);
        STUB.script(CHARGE, Reply.of(201, GatewayStub.CHARGE_SUCCEEDED).heldUntil(release));

        CompletableFuture<Response> first =
                CompletableFuture.supplyAsync(() -> pay(invoice.id(), "pay-1"));
        try {
            STUB.awaitRequests(CHARGE, 1, Duration.ofSeconds(5));

            Response list = get("/api/invoices/" + invoice.id() + "/payments");
            assertEquals(200, list.status());
            assertEquals(1, list.json().size());
            JsonNode inFlight = list.json().get(0);
            String paymentId = inFlight.get("id").asString();
            assertEquals("PENDING", inFlight.get("status").asString());
            assertEquals(0, inFlight.get("attempts").asInt());
            assertTrue(inFlight.get("chargeId").isNull());

            Response manual = post("/api/invoices/" + invoice.id() + "/pay", "");
            assertEquals(409, manual.status());
            assertEquals("PAYMENT_IN_PROGRESS", manual.text("error"));
            assertEquals(paymentId, manual.text("detail"));

            Response second = pay(invoice.id(), "pay-2");
            assertEquals(409, second.status());
            assertEquals("PAYMENT_IN_PROGRESS", second.text("error"));
            assertEquals(paymentId, second.text("detail"));

            Response replay = pay(invoice.id(), "pay-1");
            assertEquals(200, replay.status());
            assertEquals("PENDING", replay.text("status"));
            assertTrue(replay.json().get("replayed").asBoolean());

            assertFalse(first.isDone(), "answers arrived while the gateway call was held");
            assertEquals(1, STUB.requests(CHARGE).size());
        } finally {
            release.countDown();
        }
        Response done = first.get(10, TimeUnit.SECONDS);
        assertEquals(201, done.status());
        assertEquals("SUCCEEDED", done.text("status"));
        assertEquals(1, STUB.requests(CHARGE).size());
    }

    @Test
    @Tag("risk-replay")
    @DisplayName("AC-10: повтор pay-1 и \" pay-1 \" — 200, тот же платёж, replayed, без вызовов, outbox и аудита")
    void replayAnswersCurrentState() {
        InvoiceRef invoice = openInvoice();
        String paymentId = succeededPayment(invoice);
        int outboxRows = outbox().size();
        List<String> audit = auditTypes("PAYMENT", paymentId);

        for (String key : List.of("pay-1", " pay-1 ")) {
            Response replay = pay(invoice.id(), key);
            assertEquals(200, replay.status());
            assertEquals(paymentId, replay.text("id"));
            assertEquals("SUCCEEDED", replay.text("status"));
            assertTrue(replay.json().get("replayed").asBoolean());
        }
        assertEquals(1, STUB.requests(CHARGE).size());
        assertEquals(outboxRows, outbox().size());
        assertEquals(audit, auditTypes("PAYMENT", paymentId));
        assertEquals(List.of("INVOICE_ISSUED", "INVOICE_PAID"), auditTypes("INVOICE", invoice.id()));

        InvoiceRef declined = openInvoice();
        STUB.script(CHARGE, Reply.of(201, "{\"chargeId\":\"ch_3\",\"status\":\"DECLINED\",\"declineCode\":\"x\"}"));
        String failedId = pay(declined.id(), "pay-1").text("id");
        Response failedReplay = pay(declined.id(), " pay-1 ");
        assertEquals(200, failedReplay.status());
        assertEquals(failedId, failedReplay.text("id"));
        assertEquals("FAILED", failedReplay.text("status"));
        assertEquals(2, STUB.requests(CHARGE).size());
    }

    @Test
    @Tag("risk-storage")
    @Tag("risk-state")
    @DisplayName("AC-11: каждый код отказа платежа один раз — 400, 404, 422, 409; шлюз не вызывается, строк не прибавляется")
    void refusesInDocumentedOrder() {
        InvoiceRef invoice = openInvoice();
        assertError(post("/api/invoices/bad%20id/payments", "{}"), 400, "VALIDATION", "invoiceId");
        assertError(post("/api/invoices/" + invoice.id() + "/payments", "{}"), 400, "VALIDATION", "idempotencyKey");
        assertError(pay(invoice.id(), "k".repeat(65)), 400, "VALIDATION", "idempotencyKey");
        assertError(post("/api/invoices/" + invoice.id() + "/payments", "{broken"), 400, "VALIDATION", "body");
        assertError(pay("inv-unknown", "pay-1"), 404, "NOT_FOUND", "inv-unknown");
        assertError(pay("inv-unknown", "bad key"), 400, "VALIDATION", "idempotencyKey");

        Response manual = post("/api/invoices/" + invoice.id() + "/pay", "");
        assertEquals(200, manual.status());
        assertError(pay(invoice.id(), "pay-1"), 422, "INVOICE_NOT_OPEN", "PAID");

        InvoiceRef withPending = openInvoice();
        String pendingId = pendingPayment(withPending);
        assertError(pay(withPending.id(), "pay-2"), 409, "PAYMENT_IN_PROGRESS", pendingId);

        assertEquals(1, STUB.requests(CHARGE).size());
        assertEquals(1L, count("SELECT COUNT(*) FROM payments"));
    }

    @Test
    @Tag("risk-order")
    @DisplayName("AC-12: чтение платежа и платежей счёта в порядке создания при стоящих часах; 404 и 400")
    void readsPaymentsInCreationOrder() {
        InvoiceRef invoice = openInvoice();
        STUB.script(CHARGE, Reply.of(201, "{\"chargeId\":\"ch_3\",\"status\":\"DECLINED\",\"declineCode\":\"x\"}"));
        String failed = pay(invoice.id(), "pay-1").text("id");
        String succeeded = pay(invoice.id(), "pay-2").text("id");

        JsonNode single = payment(succeeded);
        assertEquals("SUCCEEDED", single.get("status").asString());
        assertFalse(single.get("replayed").asBoolean());
        assertEquals(12, fieldNames(single).size());

        Response list = get("/api/invoices/" + invoice.id() + "/payments");
        assertEquals(200, list.status());
        assertEquals(List.of(failed, succeeded), List.of(list.json().get(0).get("id").asString(),
                list.json().get(1).get("id").asString()));
        list.json().forEach(p -> assertFalse(p.get("replayed").asBoolean()));
        assertEquals("2027-03-10T12:00:00Z", list.json().get(0).get("createdAt").asString());
        assertEquals("2027-03-10T12:00:00Z", list.json().get(1).get("createdAt").asString());

        InvoiceRef empty = openInvoice();
        Response none = get("/api/invoices/" + empty.id() + "/payments");
        assertEquals(200, none.status());
        assertEquals(0, none.json().size());

        assertError(get("/api/payments/pay-unknown"), 404, "NOT_FOUND", "pay-unknown");
        assertError(get("/api/invoices/inv-unknown/payments"), 404, "NOT_FOUND", "inv-unknown");
        assertError(get("/api/payments/bad%20id"), 400, "VALIDATION", "paymentId");
        assertError(get("/api/invoices/bad%20id/payments"), 400, "VALIDATION", "invoiceId");
    }

    @Test
    @Tag("risk-contract")
    @Tag("risk-state")
    @DisplayName("AC-13: pay и void при PENDING — 409 PAYMENT_IN_PROGRESS; без PENDING — как раньше, без строк outbox")
    void manualOperationsRespectPaymentInProgress() {
        InvoiceRef withPending = openInvoice();
        String pendingId = pendingPayment(withPending);
        assertError(post("/api/invoices/" + withPending.id() + "/pay", ""), 409, "PAYMENT_IN_PROGRESS", pendingId);
        assertError(post("/api/invoices/" + withPending.id() + "/void", ""), 409, "PAYMENT_IN_PROGRESS", pendingId);
        JsonNode unchanged = invoice(withPending.id());
        assertEquals("OPEN", unchanged.get("status").asString());
        assertTrue(unchanged.get("paidAt").isNull());

        InvoiceRef plain = openInvoice();
        clock.set(T0.plus(Duration.ofHours(3)));
        Response manual = post("/api/invoices/" + plain.id() + "/pay", "");
        assertEquals(200, manual.status());
        assertEquals("PAID", manual.text("status"));
        assertEquals("2027-03-10T15:00:00Z", manual.text("paidAt"));
        assertError(post("/api/invoices/" + plain.id() + "/pay", ""), 422, "INVOICE_NOT_OPEN", "PAID");

        InvoiceRef onlyFailed = openInvoice();
        STUB.script(CHARGE, Reply.status(409));
        assertEquals("FAILED", pay(onlyFailed.id(), "pay-1").text("status"));
        Response voided = post("/api/invoices/" + onlyFailed.id() + "/void", "");
        assertEquals(200, voided.status());
        assertEquals("VOID", voided.text("status"));

        assertTrue(outbox().stream().noneMatch(row -> row.eventType().equals("INVOICE_PAID")));
    }

    static void assertError(Response reply, int status, String error, String detail) {
        assertEquals(status, reply.status(), reply.body());
        assertNotNull(reply.json(), reply.body());
        assertEquals(Map.of("error", error, "detail", detail),
                Map.of("error", reply.text("error"), "detail", reply.text("detail")));
    }

    static Set<String> fieldNames(JsonNode node) {
        return node.properties().stream().map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet());
    }
}
