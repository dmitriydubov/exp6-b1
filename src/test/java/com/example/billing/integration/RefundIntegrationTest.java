package com.example.billing.integration;

import static com.example.billing.integration.PaymentApiIntegrationTest.assertError;
import static com.example.billing.integration.PaymentApiIntegrationTest.fieldNames;
import static com.example.billing.testsupport.GatewayStub.REFUND;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.testsupport.GatewayStub;
import com.example.billing.testsupport.GatewayStub.Reply;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * Partial refunds of gateway payments over HTTP: outcomes, retries, idempotency, refusals, reads, concurrency.
 */
class RefundIntegrationTest extends PaymentIntegrationSupport {

    private static final GatewayStub STUB = GatewayStub.start();
    private static final BigDecimal PAYMENT_AMOUNT = new BigDecimal("120.50");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        register(registry, STUB, "payments-refunds");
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
    @Tag("risk-money")
    @DisplayName("AC-23: возвраты 30.00 и 90.50 — PARTIALLY_REFUNDED, затем REFUNDED; 0.01 сверху → 422 PAYMENT_NOT_REFUNDABLE")
    void refundsPaymentPartiallyThenFully() {
        InvoiceRef invoice = openInvoice();
        String paymentId = succeededPayment(invoice);

        Response first = refund(paymentId, "ref-1", "30.00");

        assertEquals(201, first.status(), first.body());
        String refundId = first.text("id");
        assertEquals(Set.of("id", "paymentId", "amount", "status", "gatewayRefundId", "failureReason", "createdAt",
                "updatedAt", "replayed"), fieldNames(first.json()));
        assertEquals(JSON.readTree("{\"id\":\"" + refundId + "\",\"paymentId\":\"" + paymentId + "\",\"amount\":\"30.00\","
                + "\"status\":\"SUCCEEDED\",\"gatewayRefundId\":\"re_1\",\"failureReason\":null,"
                + "\"createdAt\":\"2027-03-10T12:00:00Z\",\"updatedAt\":\"2027-03-10T12:00:00Z\",\"replayed\":false}"),
                first.json());
        List<GatewayStub.Request> calls = STUB.requests(REFUND);
        assertEquals(1, calls.size());
        assertEquals(refundId, calls.get(0).header("Idempotency-Key"));
        assertEquals(JSON.readTree("{\"chargeId\":\"ch_1\",\"merchantReference\":\"" + refundId + "\",\"amount\":\"30.00\"}"),
                JSON.readTree(calls.get(0).body()));
        JsonNode partially = payment(paymentId);
        assertEquals("30.00", partially.get("refundedAmount").asString());
        assertEquals("PARTIALLY_REFUNDED", partially.get("status").asString());
        OutboxRow refunded = outbox(paymentId).get(0);
        assertEquals(List.of("PAYMENT", "PAYMENT_REFUNDED"), List.of(refunded.aggregateType(), refunded.eventType()));
        assertEquals(JSON.readTree("{\"paymentId\":\"" + paymentId + "\",\"refundId\":\"" + refundId
                + "\",\"amount\":\"30.00\",\"refundedTotal\":\"30.00\"}"), refunded.payload());
        assertEquals(List.of("PAYMENT_SUCCEEDED", "PAYMENT_REFUNDED"), auditTypes("PAYMENT", paymentId));
        assertEquals("PAID", invoice(invoice.id()).get("status").asString());

        assertEquals(201, refund(paymentId, "ref-2", "90.50").status());
        JsonNode full = payment(paymentId);
        assertEquals("REFUNDED", full.get("status").asString());
        assertEquals("120.50", full.get("refundedAmount").asString());
        assertEquals("120.50", outbox(paymentId).get(1).payload().get("refundedTotal").asString());

        assertError(refund(paymentId, "ref-3", "0.01"), 422, "PAYMENT_NOT_REFUNDABLE", "REFUNDED");
        assertEquals("PAID", invoice(invoice.id()).get("status").asString());
        assertError(pay(invoice.id(), "pay-again"), 422, "INVOICE_NOT_OPEN", "PAID");
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-24: FAILED от шлюза, 400/409/422 без повторов, 503 затем 201, всегда 503 → 202 PENDING")
    void classifiesRefundAnswers() {
        String paymentId = succeededPayment(openInvoice());

        STUB.script(REFUND, Reply.of(201, "{\"refundId\":\"re_2\",\"status\":\"FAILED\"}"));
        Response failed = refund(paymentId, "ref-failed", "30.00");
        assertEquals(201, failed.status());
        assertEquals("FAILED", failed.text("status"));
        assertEquals("FAILED", failed.text("failureReason"));
        assertEquals("re_2", failed.text("gatewayRefundId"));
        assertPaymentUntouched(paymentId);

        for (int code : new int[] {400, 409, 422}) {
            int before = STUB.requests(REFUND).size();
            STUB.script(REFUND, Reply.status(code));
            Response rejected = refund(paymentId, "ref-" + code, "30.00");
            assertEquals(201, rejected.status());
            assertEquals("GATEWAY_REJECTED:" + code, rejected.text("failureReason"));
            assertEquals(before + 1, STUB.requests(REFUND).size());
        }
        assertPaymentUntouched(paymentId);

        int before = STUB.requests(REFUND).size();
        STUB.script(REFUND, Reply.status(503));
        Response retried = refund(paymentId, "ref-retry", "30.00");
        assertEquals(201, retried.status());
        assertEquals("SUCCEEDED", retried.text("status"));
        List<GatewayStub.Request> retryCalls = STUB.requests(REFUND).subList(before, before + 2);
        assertEquals(2, STUB.requests(REFUND).size() - before);
        assertEquals(retryCalls.get(0).header("Idempotency-Key"), retryCalls.get(1).header("Idempotency-Key"));

        before = STUB.requests(REFUND).size();
        STUB.always(REFUND, Reply.status(503));
        Response pending = refund(paymentId, "ref-down", "30.00");
        assertEquals(202, pending.status());
        assertEquals("PENDING", pending.text("status"));
        assertEquals(3, STUB.requests(REFUND).size() - before);
        assertEquals("30.00", payment(paymentId).get("refundedAmount").asString());
    }

    @Test
    @Tag("risk-replay")
    @DisplayName("AC-25: повтор ref-1 с \"30.00\" и \"30\" — 200 replayed без вызова; \"31.00\" — 409; повтор после REFUNDED — 200")
    void refundReplays() {
        String paymentId = succeededPayment(openInvoice());
        String refundId = refund(paymentId, "ref-1", "30.00").text("id");

        for (String amount : List.of("30.00", "30")) {
            Response replay = refund(paymentId, "ref-1", amount);
            assertEquals(200, replay.status());
            assertEquals(refundId, replay.text("id"));
            assertTrue(replay.json().get("replayed").asBoolean());
        }
        assertEquals(1, STUB.requests(REFUND).size());
        assertError(refund(paymentId, "ref-1", "31.00"), 409, "IDEMPOTENCY_CONFLICT", "ref-1");

        refund(paymentId, "ref-2", "90.50");
        assertEquals("REFUNDED", payment(paymentId).get("status").asString());
        Response late = refund(paymentId, "ref-1", "30.00");
        assertEquals(200, late.status());
        assertTrue(late.json().get("replayed").asBoolean());
    }

    @Test
    @Tag("risk-storage")
    @Tag("risk-input-cost")
    @Tag("risk-money")
    @Tag("risk-state")
    @DisplayName("AC-26: каждый код отказа возврата один раз; 1E+20000000 быстрее 1 с; остаток 40.50 с учётом PENDING")
    void refusesRefundsInDocumentedOrder() {
        String paymentId = succeededPayment(openInvoice());
        assertError(refund("bad%20id", "ref-1", "30.00"), 400, "VALIDATION", "paymentId");
        assertError(post("/api/payments/" + paymentId + "/refunds", "{\"amount\":\"30.00\"}"), 400, "VALIDATION",
                "idempotencyKey");
        Response huge = refund(paymentId, "ref-1", "1E+20000000");
        assertError(huge, 400, "VALIDATION", "amount");
        assertTrue(huge.elapsed().compareTo(Duration.ofSeconds(1)) < 0, huge.elapsed().toString());
        assertError(refund(paymentId, "ref-1", "1000000000000.00"), 400, "VALIDATION", "amount");
        assertError(post("/api/payments/" + paymentId + "/refunds", "not json"), 400, "VALIDATION", "body");
        assertError(refund("pay-unknown", "ref-1", "30.00"), 404, "NOT_FOUND", "pay-unknown");

        String pendingPaymentId = pendingPayment(openInvoice());
        assertError(refund(pendingPaymentId, "ref-1", "1.00"), 422, "PAYMENT_NOT_REFUNDABLE", "PENDING");

        assertEquals(201, refund(paymentId, "ref-1", "30.00").status());
        assertError(refund(paymentId, "ref-1", "31.00"), 409, "IDEMPOTENCY_CONFLICT", "ref-1");
        STUB.always(REFUND, Reply.status(503));
        assertEquals(202, refund(paymentId, "ref-2", "50.00").status());
        int calls = STUB.requests(REFUND).size();
        assertError(refund(paymentId, "ref-3", "40.51"), 422, "REFUND_EXCEEDS_PAYMENT", "40.50");
        assertEquals(calls, STUB.requests(REFUND).size());
        assertEquals(2L, count("SELECT COUNT(*) FROM refunds"));

        STUB.always(REFUND, Reply.of(201, GatewayStub.REFUND_SUCCEEDED));
        assertEquals(201, refund(paymentId, "ref-3", "40.50").status());
    }

    @Test
    @Tag("risk-order")
    @DisplayName("AC-27: возвраты платежа в порядке создания при стоящих часах, пустой список, 404 без платежа")
    void listsRefundsInCreationOrder() {
        String paymentId = succeededPayment(openInvoice());
        String first = refund(paymentId, "ref-1", "30.00").text("id");
        String second = refund(paymentId, "ref-2", "20.00").text("id");

        Response list = get("/api/payments/" + paymentId + "/refunds");

        assertEquals(200, list.status());
        assertEquals(List.of(first, second), List.of(list.json().get(0).get("id").asString(),
                list.json().get(1).get("id").asString()));
        list.json().forEach(refund -> {
            assertFalse(refund.get("replayed").asBoolean());
            assertEquals(9, fieldNames(refund).size());
            assertEquals("2027-03-10T12:00:00Z", refund.get("createdAt").asString());
        });
        String other = succeededPayment(openInvoice());
        assertEquals(0, get("/api/payments/" + other + "/refunds").json().size());
        assertError(get("/api/payments/pay-unknown/refunds"), 404, "NOT_FOUND", "pay-unknown");
        assertError(get("/api/payments/bad%20id/refunds"), 400, "VALIDATION", "paymentId");
    }

    @Test
    @Tag("risk-race")
    @Tag("risk-money")
    @Tag("risk-replay")
    @DisplayName("AC-28: 10 параллельных возвратов по 20.00 — 6 × 201 и 4 × 422; одинаковые ключи — один возврат и один вызов")
    void concurrentRefundsNeverExceedPayment() throws Exception {
        STUB.always(REFUND, Reply.of(201, GatewayStub.REFUND_SUCCEEDED).delayed(Duration.ofMillis(100)));
        String paymentId = succeededPayment(openInvoice());
        AtomicBoolean sampling = new AtomicBoolean(true);
        AtomicReference<BigDecimal> maxCommitted = new AtomicReference<>(BigDecimal.ZERO);
        Thread sampler = new Thread(() -> {
            while (sampling.get()) {
                BigDecimal sum = jdbc.sql("SELECT COALESCE(SUM(amount), 0) FROM refunds "
                                + "WHERE payment_id = ? AND status IN ('SUCCEEDED', 'PENDING')")
                        .param(paymentId).query(BigDecimal.class).single();
                maxCommitted.accumulateAndGet(sum, BigDecimal::max);
            }
        });
        sampler.start();
        List<Callable<Response>> distinct = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            String key = "ref-" + i;
            distinct.add(() -> refund(paymentId, key, "20.00"));
        }
        List<Response> replies;
        try {
            replies = concurrently(distinct);
        } finally {
            sampling.set(false);
            sampler.join();
        }

        assertTrue(replies.stream().noneMatch(Response::isServerError), replies.toString());
        assertEquals(6, replies.stream().filter(r -> r.status() == 201).count(), replies.toString());
        assertEquals(4, replies.stream().filter(r -> r.status() == 422
                && "REFUND_EXCEEDS_PAYMENT".equals(r.text("error"))).count());
        JsonNode payment = payment(paymentId);
        assertEquals("120.00", payment.get("refundedAmount").asString());
        assertEquals("PARTIALLY_REFUNDED", payment.get("status").asString());
        BigDecimal succeededSum = jdbc.sql("SELECT SUM(amount) FROM refunds WHERE payment_id = ? AND status = 'SUCCEEDED'")
                .param(paymentId).query(BigDecimal.class).single();
        assertEquals(0, new BigDecimal("120.00").compareTo(succeededSum));
        assertTrue(maxCommitted.get().compareTo(PAYMENT_AMOUNT) <= 0, maxCommitted.get().toString());

        String samePayment = succeededPayment(openInvoice());
        int callsBefore = STUB.requests(REFUND).size();
        List<Callable<Response>> same = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            same.add(() -> refund(samePayment, "ref-x", "20.00"));
        }
        List<Response> replays = concurrently(same);
        assertTrue(replays.stream().noneMatch(Response::isServerError), replays.toString());
        assertEquals(1, replays.stream().filter(r -> r.status() == 201).count());
        assertEquals(9, replays.stream().filter(r -> r.status() == 200 && r.json().get("replayed").asBoolean()).count());
        assertEquals(1L, count("SELECT COUNT(*) FROM refunds WHERE payment_id = ?", samePayment));
        assertEquals(callsBefore + 1, STUB.requests(REFUND).size());
    }

    private void assertPaymentUntouched(String paymentId) {
        JsonNode payment = payment(paymentId);
        assertEquals("SUCCEEDED", payment.get("status").asString());
        assertEquals("0.00", payment.get("refundedAmount").asString());
        assertEquals(List.of(), outbox(paymentId));
    }
}
