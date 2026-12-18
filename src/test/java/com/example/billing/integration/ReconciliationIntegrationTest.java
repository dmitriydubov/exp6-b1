package com.example.billing.integration;

import static com.example.billing.testsupport.GatewayStub.CHARGE;
import static com.example.billing.testsupport.GatewayStub.CHARGE_STATUS;
import static com.example.billing.testsupport.GatewayStub.REFUND;
import static com.example.billing.testsupport.GatewayStub.REFUND_STATUS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.testsupport.GatewayStub;
import com.example.billing.testsupport.GatewayStub.Reply;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * {@code POST /api/payments/reconcile} over payments and refunds stuck in {@code PENDING}.
 */
class ReconciliationIntegrationTest extends PaymentIntegrationSupport {

    private static final GatewayStub STUB = GatewayStub.start();
    private static final Instant BEFORE_THRESHOLD = Instant.parse("2027-03-10T12:14:59Z");
    private static final Instant THRESHOLD = Instant.parse("2027-03-10T12:15:00Z");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        register(registry, STUB, "payments-reconcile");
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
    @Tag("risk-time")
    @DisplayName("AC-20: граница stuck-after и итог 200 SUCCEEDED — платёж, счёт PAID с paidAt сверки, outbox и аудит")
    void reconcilesSucceededCharge() {
        InvoiceRef invoice = openInvoice();
        String paymentId = exhaustedPayment(invoice);
        succeededPayment(openInvoice());
        STUB.script(CHARGE, Reply.status(422));
        pay(openInvoice().id(), "pay-failed");
        STUB.always(CHARGE_STATUS, Reply.of(200, "{\"chargeId\":\"ch_7\",\"status\":\"SUCCEEDED\",\"declineCode\":null}"));

        clock.set(BEFORE_THRESHOLD);
        assertCounters(reconcile(), 0, 0, 0, 0);
        assertEquals(0, STUB.requests(CHARGE_STATUS).size());

        clock.set(THRESHOLD);
        assertCounters(reconcile(), 1, 1, 0, 0);
        assertEquals(1, STUB.requests(CHARGE_STATUS).size());
        assertEquals("merchantReference=" + paymentId, STUB.requests(CHARGE_STATUS).get(0).query());
        JsonNode payment = payment(paymentId);
        assertEquals("SUCCEEDED", payment.get("status").asString());
        assertEquals("ch_7", payment.get("chargeId").asString());
        JsonNode paid = invoice(invoice.id());
        assertEquals("PAID", paid.get("status").asString());
        assertEquals("2027-03-10T12:15:00Z", paid.get("paidAt").asString());
        assertEquals("2027-03-10T12:15:00Z", outbox(invoice.id()).get(0).payload().get("paidAt").asString());
        assertEquals(List.of("PAYMENT_SUCCEEDED"), auditTypes("PAYMENT", paymentId));
        assertEquals(List.of("INVOICE_ISSUED", "INVOICE_PAID"), auditTypes("INVOICE", invoice.id()));
    }

    @Test
    @DisplayName("AC-20: 200 DECLINED → failed, DECLINED:<код>, outbox PAYMENT_FAILED")
    void reconcilesDeclinedCharge() {
        String paymentId = exhaustedPayment(openInvoice());
        STUB.always(CHARGE_STATUS, Reply.of(200, "{\"chargeId\":\"ch_7\",\"status\":\"DECLINED\",\"declineCode\":\"expired\"}"));
        clock.set(THRESHOLD);

        assertCounters(reconcile(), 1, 0, 1, 0);

        JsonNode payment = payment(paymentId);
        assertEquals("FAILED", payment.get("status").asString());
        assertEquals("DECLINED:expired", payment.get("failureReason").asString());
        assertEquals("PAYMENT_FAILED", outbox(paymentId).get(0).eventType());
    }

    @Test
    @DisplayName("AC-20: 200 PENDING → stillPending без изменений")
    void keepsPendingCharge() {
        String paymentId = exhaustedPayment(openInvoice());
        JsonNode before = payment(paymentId);
        STUB.always(CHARGE_STATUS, Reply.of(200, "{\"chargeId\":\"ch_7\",\"status\":\"PENDING\",\"declineCode\":null}"));
        clock.set(THRESHOLD);

        assertCounters(reconcile(), 1, 0, 0, 1);

        assertEquals(before, payment(paymentId));
        assertEquals(List.of(), outbox());
    }

    @Test
    @DisplayName("AC-20: 404 → failed, NOT_CHARGED, outbox PAYMENT_FAILED")
    void failsChargeUnknownToGateway() {
        String paymentId = exhaustedPayment(openInvoice());
        clock.set(THRESHOLD);

        assertCounters(reconcile(), 1, 0, 1, 0);

        JsonNode payment = payment(paymentId);
        assertEquals("FAILED", payment.get("status").asString());
        assertEquals("NOT_CHARGED", payment.get("failureReason").asString());
        assertEquals("NOT_CHARGED", outbox(paymentId).get(0).payload().get("reason").asString());
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-20: 503 → stillPending без изменений, один запрос статуса за прогон")
    void keepsChargeWhenGatewayUnavailable() {
        String paymentId = exhaustedPayment(openInvoice());
        JsonNode before = payment(paymentId);
        STUB.always(CHARGE_STATUS, Reply.status(503));
        clock.set(THRESHOLD);

        assertCounters(reconcile(), 1, 0, 0, 1);

        assertEquals(1, STUB.requests(CHARGE_STATUS).size());
        assertEquals(before, payment(paymentId));
    }

    @Test
    @Tag("risk-time")
    @DisplayName("AC-21: сверка возврата — SUCCEEDED, FAILED, 404, 503; счётчики складывают платежи и возвраты")
    void reconcilesStuckRefunds() {
        RefundCase succeeded = stuckRefund();
        STUB.always(REFUND_STATUS, Reply.of(200, "{\"refundId\":\"re_7\",\"status\":\"SUCCEEDED\"}"));
        assertCounters(reconcile(), 2, 1, 0, 1);
        JsonNode closed = refundView(succeeded);
        assertEquals("SUCCEEDED", closed.get("status").asString());
        assertEquals("re_7", closed.get("gatewayRefundId").asString());
        JsonNode payment = payment(succeeded.paymentId());
        assertEquals("30.00", payment.get("refundedAmount").asString());
        assertEquals("PARTIALLY_REFUNDED", payment.get("status").asString());
        assertEquals("PAYMENT_REFUNDED", outbox(succeeded.paymentId()).get(0).eventType());

        RefundCase failed = stuckRefund();
        STUB.always(REFUND_STATUS, Reply.of(200, "{\"refundId\":\"re_8\",\"status\":\"FAILED\"}"));
        assertCounters(reconcile(), 2, 0, 1, 1);
        assertEquals("FAILED", refundView(failed).get("failureReason").asString());
        assertEquals("0.00", payment(failed.paymentId()).get("refundedAmount").asString());

        RefundCase missing = stuckRefund();
        STUB.always(REFUND_STATUS, Reply.status(404));
        assertCounters(reconcile(), 2, 0, 1, 1);
        assertEquals("NOT_REFUNDED", refundView(missing).get("failureReason").asString());

        RefundCase down = stuckRefund();
        STUB.always(REFUND_STATUS, Reply.status(503));
        assertCounters(reconcile(), 2, 0, 0, 2);
        assertEquals("PENDING", refundView(down).get("status").asString());
        assertEquals("SUCCEEDED", payment(down.paymentId()).get("status").asString());
    }

    private record RefundCase(String paymentId, String refundId) {
    }

    /**
     * Fresh tables: a refund of 30.00 stuck after exhausted retries, and a stuck payment of another invoice whose
     * status query answers {@code PENDING}; the clock is moved to the threshold.
     */
    private RefundCase stuckRefund() {
        resetPaymentState();
        String paymentId = succeededPayment(openInvoice());
        STUB.script(REFUND, Reply.status(503), Reply.status(503), Reply.status(503));
        Response pending = refund(paymentId, "ref-1", "30.00");
        assertEquals(202, pending.status());
        exhaustedPayment(openInvoice());
        STUB.always(CHARGE_STATUS, Reply.of(200, "{\"chargeId\":\"ch_5\",\"status\":\"PENDING\",\"declineCode\":null}"));
        clock.set(THRESHOLD);
        return new RefundCase(paymentId, pending.text("id"));
    }

    private JsonNode refundView(RefundCase refundCase) {
        for (JsonNode refund : get("/api/payments/" + refundCase.paymentId() + "/refunds").json()) {
            if (refund.get("id").asString().equals(refundCase.refundId())) {
                return refund;
            }
        }
        throw new AssertionError("refund not listed");
    }

    private static void assertCounters(Response reply, int checked, int succeeded, int failed, int stillPending) {
        assertEquals(200, reply.status(), reply.body());
        assertTrue(reply.json().isObject());
        assertEquals(JSON.readTree("{\"checked\":" + checked + ",\"succeeded\":" + succeeded + ",\"failed\":" + failed
                + ",\"stillPending\":" + stillPending + "}"), reply.json());
    }
}
