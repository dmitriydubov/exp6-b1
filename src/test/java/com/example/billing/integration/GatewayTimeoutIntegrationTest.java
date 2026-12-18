package com.example.billing.integration;

import static com.example.billing.testsupport.GatewayStub.CHARGE;
import static com.example.billing.testsupport.GatewayStub.CHARGE_STATUS;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.billing.testsupport.GatewayStub;
import com.example.billing.testsupport.GatewayStub.Reply;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Gateway answers slower than {@code read-timeout} (PT0.3S here) are transient errors.
 */
class GatewayTimeoutIntegrationTest extends PaymentIntegrationSupport {

    private static final GatewayStub STUB = GatewayStub.start();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        register(registry, STUB, "payments-timeout");
        registry.add("billing.gateway.read-timeout", () -> "PT0.3S");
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
    @Tag("risk-infra-errors")
    @DisplayName("AC-6: первый ответ дольше read-timeout, второй 201 — 2 вызова с одним ключом и телом, 201 SUCCEEDED, attempts 2")
    void retriesAfterReadTimeout() {
        InvoiceRef invoice = openInvoice();
        STUB.script(CHARGE, Reply.of(201, GatewayStub.CHARGE_SUCCEEDED).delayed(Duration.ofSeconds(1)));

        Response paid = pay(invoice.id(), "pay-1");

        assertEquals(201, paid.status(), paid.body());
        assertEquals("SUCCEEDED", paid.text("status"));
        assertEquals(2, paid.json().get("attempts").asInt());
        List<GatewayStub.Request> calls = STUB.requests(CHARGE);
        assertEquals(2, calls.size());
        assertEquals(calls.get(0).header("Idempotency-Key"), calls.get(1).header("Idempotency-Key"));
        assertEquals(calls.get(0).body(), calls.get(1).body());
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-7: каждый ответ дольше read-timeout — 3 вызова, 202 PENDING, attempts 3")
    void exhaustsRetriesOnTimeouts() {
        InvoiceRef invoice = openInvoice();
        STUB.always(CHARGE, Reply.of(201, GatewayStub.CHARGE_SUCCEEDED).delayed(Duration.ofSeconds(1)));

        Response pending = pay(invoice.id(), "pay-1");

        assertEquals(202, pending.status());
        assertEquals(3, pending.json().get("attempts").asInt());
        assertEquals(3, STUB.requests(CHARGE).size());
        assertEquals("OPEN", invoice(invoice.id()).get("status").asString());
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-20: запрос статуса дольше read-timeout — stillPending, один вызов за прогон")
    void reconciliationTimeoutKeepsPayment() {
        STUB.always(CHARGE, Reply.status(503));
        String paymentId = pay(openInvoice().id(), "pay-1").text("id");
        STUB.always(CHARGE_STATUS, Reply.of(200, "{\"chargeId\":\"ch_7\",\"status\":\"SUCCEEDED\",\"declineCode\":null}")
                .delayed(Duration.ofSeconds(1)));
        clock.set(Instant.parse("2027-03-10T12:15:00Z"));

        Response reconciled = reconcile();

        assertEquals(JSON.readTree("{\"checked\":1,\"succeeded\":0,\"failed\":0,\"stillPending\":1}"), reconciled.json());
        assertEquals(1, STUB.requests(CHARGE_STATUS).size());
        assertEquals("PENDING", payment(paymentId).get("status").asString());
    }
}
