package com.example.billing.integration;

import static com.example.billing.testsupport.GatewayStub.CHARGE_STATUS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.billing.testsupport.GatewayStub;
import com.example.billing.testsupport.GatewayStub.Reply;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Background reconciliation every PT0.2S with stuck-after PT1M.
 */
class ReconcileSchedulerIntegrationTest extends PaymentIntegrationSupport {

    private static final GatewayStub STUB = GatewayStub.start();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        register(registry, STUB, "payments-scheduler");
        registry.add("billing.payments.reconcile-interval", () -> "PT0.2S");
        registry.add("billing.payments.stuck-after", () -> "PT1M");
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
    @DisplayName("AC-22: фоновая сверка без вызова /reconcile закрывает зависший платёж и оплачивает счёт не позже чем за 5 с")
    void backgroundReconciliationClosesStuckPayment() {
        InvoiceRef invoice = openInvoice();
        String paymentId = exhaustedPayment(invoice);
        STUB.always(CHARGE_STATUS, Reply.of(200, "{\"chargeId\":\"ch_7\",\"status\":\"SUCCEEDED\",\"declineCode\":null}"));
        assertEquals("PENDING", payment(paymentId).get("status").asString());

        clock.set(T0.plus(Duration.ofMinutes(2)));

        await().atMost(Duration.ofSeconds(5)).until(() -> "SUCCEEDED".equals(payment(paymentId).get("status").asString()));
        assertEquals("PAID", invoice(invoice.id()).get("status").asString());
        assertEquals("ch_7", payment(paymentId).get("chargeId").asString());
    }
}
