package com.example.billing.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.testsupport.GatewayStub;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Gateway address points at a closed port: every connection attempt is refused.
 */
class GatewayUnavailableIntegrationTest extends PaymentIntegrationSupport {

    private static final GatewayStub UNUSED_STUB = GatewayStub.start();
    private static final String CLOSED_PORT = GatewayStub.closedPortUrl();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        register(registry, UNUSED_STUB, "payments-unavailable");
        registry.add("billing.gateway.base-url", () -> CLOSED_PORT);
    }

    @AfterAll
    static void stopStub() {
        UNUSED_STUB.close();
    }

    @Override
    protected GatewayStub stub() {
        return UNUSED_STUB;
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-7: шлюз на закрытом порту — 3 попытки соединения, 202 PENDING без chargeId, счёт OPEN, outbox пуст")
    void closedPortLeavesPaymentPending() {
        InvoiceRef invoice = openInvoice();

        Response pending = pay(invoice.id(), "pay-1");

        assertEquals(202, pending.status(), pending.body());
        assertEquals("PENDING", pending.text("status"));
        assertTrue(pending.json().get("chargeId").isNull());
        assertTrue(pending.json().get("failureReason").isNull());
        assertEquals(3, pending.json().get("attempts").asInt());
        assertEquals(3, gatewayCalls.calls("charge").size());
        assertEquals(0, UNUSED_STUB.requests().size());
        assertEquals("OPEN", invoice(invoice.id()).get("status").asString());
        assertEquals(List.of(), outbox());
    }
}
