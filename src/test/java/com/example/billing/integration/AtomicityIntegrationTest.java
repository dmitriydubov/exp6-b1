package com.example.billing.integration;

import static com.example.billing.testsupport.GatewayStub.CHARGE_STATUS;
import static com.example.billing.testsupport.GatewayStub.REFUND;
import static com.example.billing.testsupport.GatewayStub.REFUND_STATUS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.example.billing.application.AuditEventRepository;
import com.example.billing.domain.AuditEvent;
import com.example.billing.testsupport.GatewayStub;
import com.example.billing.testsupport.GatewayStub.Reply;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;

/**
 * The outcome step writes payment, invoice, outbox and audit in one transaction: a failure on its last write
 * (the audit event) rolls everything back, and the record stays for reconciliation.
 */
class AtomicityIntegrationTest extends PaymentIntegrationSupport {

    private static final GatewayStub STUB = GatewayStub.start();
    private static final Set<String> FAIL_ON = ConcurrentHashMap.newKeySet();

    @MockitoSpyBean
    AuditEventRepository auditEvents;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        register(registry, STUB, "payments-atomicity");
    }

    @AfterAll
    static void stopStub() {
        STUB.close();
    }

    @Override
    protected GatewayStub stub() {
        return STUB;
    }

    @BeforeEach
    void failSelectedAuditEvents() {
        FAIL_ON.clear();
        doAnswer(invocation -> {
            AuditEvent event = invocation.getArgument(0);
            if (FAIL_ON.contains(event.eventType())) {
                throw new IllegalStateException("audit storage failure");
            }
            return invocation.callRealMethod();
        }).when(auditEvents).append(any());
    }

    @AfterEach
    void stopFailing() {
        FAIL_ON.clear();
    }

    @Test
    @Tag("risk-atomicity")
    @DisplayName("AC-36: сбой на INVOICE_PAID при ответе шлюза — 500, всё откатано, платёж PENDING; сверка затем закрывает")
    void gatewayOutcomeRollsBack() {
        InvoiceRef invoice = openInvoice();
        FAIL_ON.add("INVOICE_PAID");

        Response failed = pay(invoice.id(), "pay-1");

        assertEquals(500, failed.status(), failed.body());
        String paymentId = onlyPaymentId(invoice);
        assertRolledBack(invoice, paymentId);

        FAIL_ON.clear();
        reconcileSucceeds(invoice, paymentId);
    }

    @Test
    @Tag("risk-atomicity")
    @DisplayName("AC-36: сбой на INVOICE_PAID при вебхуке — 500, событие не сохранено, та же доставка затем → APPLIED")
    void webhookRollsBack() {
        InvoiceRef invoice = openInvoice();
        String paymentId = pendingPayment(invoice);
        String body = chargeEvent("evt_1", "charge.succeeded", "ch_9", paymentId, "2027-03-10T11:59:00Z", null);
        FAIL_ON.add("INVOICE_PAID");

        assertEquals(500, webhook(body).status());

        assertRolledBack(invoice, paymentId);
        assertEquals(0L, count("SELECT COUNT(*) FROM payment_gateway_events"));
        FAIL_ON.clear();
        assertEquals("APPLIED", webhook(body).text("outcome"));
        assertEquals("PAID", invoice(invoice.id()).get("status").asString());
    }

    @Test
    @Tag("risk-atomicity")
    @DisplayName("AC-36: сбой на INVOICE_PAID при сверке — 500, всё откатано; следующая сверка закрывает")
    void reconciliationRollsBack() {
        InvoiceRef invoice = openInvoice();
        String paymentId = exhaustedPayment(invoice);
        FAIL_ON.add("INVOICE_PAID");
        clock.set(T0.plus(Duration.ofMinutes(16)));
        STUB.always(CHARGE_STATUS, Reply.of(200, "{\"chargeId\":\"ch_7\",\"status\":\"SUCCEEDED\",\"declineCode\":null}"));

        assertEquals(500, reconcile().status());

        assertRolledBack(invoice, paymentId);
        FAIL_ON.clear();
        reconcileSucceeds(invoice, paymentId);
    }

    @Test
    @Tag("risk-atomicity")
    @DisplayName("AC-36: сбой на PAYMENT_REFUNDED — 500, возврат PENDING, refundedAmount прежний; сверка затем закрывает")
    void refundOutcomeRollsBack() {
        InvoiceRef invoice = openInvoice();
        String paymentId = succeededPayment(invoice);
        FAIL_ON.add("PAYMENT_REFUNDED");

        assertEquals(500, refund(paymentId, "ref-1", "30.00").status());

        JsonNode refund = get("/api/payments/" + paymentId + "/refunds").json().get(0);
        assertEquals("PENDING", refund.get("status").asString());
        JsonNode payment = payment(paymentId);
        assertEquals("SUCCEEDED", payment.get("status").asString());
        assertEquals("0.00", payment.get("refundedAmount").asString());
        assertEquals(List.of(), outbox(paymentId));
        assertEquals(List.of("PAYMENT_SUCCEEDED"), auditTypes("PAYMENT", paymentId));
        assertEquals(1, STUB.requests(REFUND).size());

        FAIL_ON.clear();
        clock.set(T0.plus(Duration.ofMinutes(16)));
        STUB.always(REFUND_STATUS, Reply.of(200, "{\"refundId\":\"re_7\",\"status\":\"SUCCEEDED\"}"));
        assertEquals(1, reconcile().json().get("succeeded").asInt());
        assertEquals("30.00", payment(paymentId).get("refundedAmount").asString());
        assertEquals("PAYMENT_REFUNDED", outbox(paymentId).get(0).eventType());
    }

    private void assertRolledBack(InvoiceRef invoice, String paymentId) {
        JsonNode payment = payment(paymentId);
        assertEquals("PENDING", payment.get("status").asString());
        JsonNode open = invoice(invoice.id());
        assertEquals("OPEN", open.get("status").asString());
        assertEquals(true, open.get("paidAt").isNull());
        assertEquals(List.of(), outbox());
        assertEquals(List.of(), auditTypes("PAYMENT", paymentId));
        assertEquals(List.of("INVOICE_ISSUED"), auditTypes("INVOICE", invoice.id()));
    }

    private void reconcileSucceeds(InvoiceRef invoice, String paymentId) {
        clock.set(T0.plus(Duration.ofMinutes(16)));
        STUB.always(CHARGE_STATUS, Reply.of(200, "{\"chargeId\":\"ch_7\",\"status\":\"SUCCEEDED\",\"declineCode\":null}"));
        assertEquals(JSON.readTree("{\"checked\":1,\"succeeded\":1,\"failed\":0,\"stillPending\":0}"), reconcile().json());
        assertEquals("SUCCEEDED", payment(paymentId).get("status").asString());
        assertEquals("PAID", invoice(invoice.id()).get("status").asString());
        assertEquals(1, outbox(invoice.id()).size());
    }

    private String onlyPaymentId(InvoiceRef invoice) {
        JsonNode payments = get("/api/invoices/" + invoice.id() + "/payments").json();
        assertEquals(1, payments.size());
        return payments.get(0).get("id").asString();
    }
}
