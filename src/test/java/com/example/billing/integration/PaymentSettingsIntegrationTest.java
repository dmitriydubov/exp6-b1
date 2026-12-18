package com.example.billing.integration;

import static com.example.billing.integration.PaymentApiIntegrationTest.assertError;
import static com.example.billing.testsupport.GatewayStub.CHARGE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.testsupport.GatewayStub;
import com.example.billing.testsupport.GatewayStub.Reply;
import java.io.InputStream;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Defaults of {@code application.properties} and overrides: one attempt, PT1M signature window, PT0.3S read timeout.
 */
class PaymentSettingsIntegrationTest extends PaymentIntegrationSupport {

    private static final GatewayStub STUB = GatewayStub.start();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        register(registry, STUB, "payments-settings");
        registry.add("billing.gateway.max-attempts", () -> "1");
        registry.add("billing.gateway.signature-tolerance", () -> "PT1M");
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
    @Tag("risk-time")
    @DisplayName("AC-33: умолчания в application.properties; max-attempts 1, signature-tolerance PT1M, read-timeout PT0.3S работают")
    void defaultsAndOverrides() throws Exception {
        Properties file = new Properties();
        try (InputStream in = new ClassPathResource("application.properties").getInputStream()) {
            file.load(in);
        }
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("billing.gateway.base-url", "http://localhost:8099");
        expected.put("billing.gateway.connect-timeout", "PT1S");
        expected.put("billing.gateway.read-timeout", "PT2S");
        expected.put("billing.gateway.max-attempts", "3");
        expected.put("billing.gateway.initial-backoff", "PT0.2S");
        expected.put("billing.gateway.currency", "USD");
        expected.put("billing.gateway.webhook-secret", "${BILLING_GATEWAY_WEBHOOK_SECRET:local-dev-secret}");
        expected.put("billing.gateway.signature-tolerance", "PT5M");
        expected.put("billing.payments.stuck-after", "PT15M");
        expected.put("billing.payments.reconcile-interval", "PT1M");
        expected.put("billing.outbox.publish-interval", "PT1S");
        expected.put("spring.sql.init.mode", "never");
        expected.forEach((key, value) -> assertEquals(value, file.getProperty(key), key));

        STUB.always(CHARGE, Reply.status(503));
        Response once = pay(openInvoice().id(), "pay-1");
        assertEquals(202, once.status());
        assertEquals(1, once.json().get("attempts").asInt());
        assertEquals(1, STUB.requests(CHARGE).size());

        String body = chargeEvent("evt_1", "charge.succeeded", "ch_1", "unknown-1", "2027-03-10T11:59:00Z", null);
        assertError(webhook(body, signatureHeader(T0_EPOCH_SECONDS - 61, body)), 401, "STALE_SIGNATURE", "t");
        assertEquals("UNKNOWN_PAYMENT", webhook(body, signatureHeader(T0_EPOCH_SECONDS - 60, body)).text("outcome"));

        STUB.always(CHARGE, Reply.of(201, GatewayStub.CHARGE_SUCCEEDED).delayed(Duration.ofSeconds(1)));
        Response slow = pay(openInvoice().id(), "pay-1");
        assertEquals(202, slow.status());
        Duration call = gatewayCalls.calls("charge").get(1).duration();
        assertTrue(call.compareTo(Duration.ofMillis(250)) >= 0 && call.compareTo(Duration.ofMillis(900)) < 0,
                call.toString());
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-7: при max-attempts 1 — один вызов, attempts 1, PENDING")
    void singleAttempt() {
        STUB.always(CHARGE, Reply.status(500));

        Response pending = pay(openInvoice().id(), "pay-1");

        assertEquals(202, pending.status());
        assertEquals("PENDING", pending.text("status"));
        assertEquals(1, pending.json().get("attempts").asInt());
        assertEquals(1, STUB.requests(CHARGE).size());
    }
}
