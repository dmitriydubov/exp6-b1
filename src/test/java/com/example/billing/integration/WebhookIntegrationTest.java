package com.example.billing.integration;

import static com.example.billing.integration.PaymentApiIntegrationTest.assertError;
import static com.example.billing.testsupport.GatewayStub.CHARGE_STATUS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.testsupport.GatewayStub;
import com.example.billing.testsupport.GatewayStub.Reply;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * Charge notifications of the gateway over HTTP: signature, body validation, outcomes, duplicates, concurrency.
 */
class WebhookIntegrationTest extends PaymentIntegrationSupport {

    private static final GatewayStub STUB = GatewayStub.start();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        register(registry, STUB, "payments-webhook");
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
    @Tag("risk-input-cost")
    @DisplayName("AC-14: 401 на неверный заголовок, давность и подпись; после 401 ничего не сохранено, та же доставка → APPLIED")
    void signatureRefusalsChangeNothing() {
        InvoiceRef invoice = openInvoice();
        String paymentId = pendingPayment(invoice);
        String body = chargeEvent("evt_1", "charge.succeeded", "ch_9", paymentId, "2027-03-10T11:59:00Z", null);
        String hex = signature(SECRET, Long.toString(T0_EPOCH_SECONDS), body.getBytes(StandardCharsets.UTF_8));
        String t = Long.toString(T0_EPOCH_SECONDS);

        assertError(webhook(body, null), 401, "INVALID_SIGNATURE", "Gateway-Signature");
        for (String header : List.of("garbage", "t=abc,v1=" + hex, "v1=" + hex + ",t=" + t, "t=" + t, "t=" + t + ",v1=",
                "t=" + t + ", v1=" + hex)) {
            assertError(webhook(body, header), 401, "INVALID_SIGNATURE", "Gateway-Signature");
        }
        for (long stale : new long[] {1_804_679_699L, 1_804_680_301L, 999_999_999_999_999_999L}) {
            assertError(webhook(body, signatureHeader(stale, body)), 401, "STALE_SIGNATURE", "t");
        }
        assertError(webhook(body, "t=1804679699,v1=" + "0".repeat(64)), 401, "STALE_SIGNATURE", "t");
        assertError(webhook(body, "t=" + t + ",v1=" + signature("other-secret", t, body.getBytes(StandardCharsets.UTF_8))),
                401, "INVALID_SIGNATURE", "v1");
        assertError(webhook(body.replace("ch_9", "ch_8"), "t=" + t + ",v1=" + hex), 401, "INVALID_SIGNATURE", "v1");
        assertError(webhook(body, "t=" + t + ",v1=" + hex.toUpperCase()), 401, "INVALID_SIGNATURE", "v1");
        assertError(webhook("not json", null), 401, "INVALID_SIGNATURE", "Gateway-Signature");
        Response huge = webhook(body, "t=" + "9".repeat(3998));
        assertError(huge, 401, "INVALID_SIGNATURE", "Gateway-Signature");
        assertTrue(huge.elapsed().compareTo(Duration.ofSeconds(1)) < 0, huge.elapsed().toString());

        assertEquals(0L, count("SELECT COUNT(*) FROM payment_gateway_events"));
        assertEquals("PENDING", payment(paymentId).get("status").asString());
        assertEquals(List.of(), outbox());

        for (long edge : new long[] {1_804_679_700L, 1_804_680_300L}) {
            String edgeBody = chargeEvent("evt_edge_" + edge, "charge.succeeded", "ch_9", "unknown-" + edge,
                    "2027-03-10T11:59:00Z", null);
            assertEquals("UNKNOWN_PAYMENT", webhook(edgeBody, signatureHeader(edge, edgeBody)).text("outcome"));
        }
        Response applied = webhook(body, "t=" + t + ",v1=" + hex);
        assertEquals(200, applied.status());
        assertEquals("APPLIED", applied.text("outcome"));
    }

    @Test
    @DisplayName("AC-15: подпись считается по сырому телу — тело с пробелами и другим порядком ключей принимается как есть")
    void signatureIsOverRawBody() {
        String paymentId = pendingPayment(openInvoice());
        String pretty = "{\n  \"type\" : \"charge.succeeded\",\n  \"merchantReference\" : \"" + paymentId
                + "\",\n  \"eventId\" : \"evt_1\",\n  \"occurredAt\" : \"2027-03-10T11:59:00Z\",\n  \"chargeId\" : \"ch_9\"\n}";
        String compact = chargeEvent("evt_1", "charge.succeeded", "ch_9", paymentId, "2027-03-10T11:59:00Z", null);

        assertError(webhook(pretty, signatureHeader(T0_EPOCH_SECONDS, compact)), 401, "INVALID_SIGNATURE", "v1");
        Response applied = webhook(pretty, signatureHeader(T0_EPOCH_SECONDS, pretty));

        assertEquals(200, applied.status(), applied.body());
        assertEquals("APPLIED", applied.text("outcome"));
        assertEquals("SUCCEEDED", payment(paymentId).get("status").asString());
    }

    @Test
    @Tag("risk-storage")
    @Tag("risk-input-cost")
    @DisplayName("AC-16: тело с верной подписью — 400 VALIDATION body или имя поля, событие с 400 не сохраняется")
    void validatesSignedBody() {
        String paymentId = pendingPayment(openInvoice());
        Map<String, String> cases = new java.util.LinkedHashMap<>();
        cases.put("not json", "body");
        cases.put("[]", "body");
        cases.put("", "body");
        cases.put("{\"type\":\"charge.succeeded\"}", "eventId");
        cases.put("{\"eventId\":\"evt_1\",\"type\":\"\"}", "type");
        cases.put("{\"eventId\":\"evt_1\",\"type\":\"charge.succeeded\"}", "chargeId");
        cases.put("{\"eventId\":\"evt_1\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_1\"}", "merchantReference");
        cases.put("{\"eventId\":\"evt_1\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_1\",\"merchantReference\":\"x\"}",
                "occurredAt");
        cases.put(chargeEvent("evt_1", "charge.refunded", "ch_1", paymentId, "2027-03-10T11:59:00Z", null), "type");
        cases.put(chargeEvent("evt_1", "charge.succeeded", "ch_1", paymentId, "2027-03-10", null), "occurredAt");
        cases.put(chargeEvent("evt_1", "charge.succeeded", "ch_1", paymentId, "1".repeat(10_000), null), "occurredAt");
        cases.put(chargeEvent("e".repeat(201), "charge.succeeded", "ch_1", paymentId, "2027-03-10T11:59:00Z", null),
                "eventId");
        cases.forEach((body, field) -> {
            Response reply = webhook(body);
            assertError(reply, 400, "VALIDATION", field);
            assertTrue(reply.elapsed().compareTo(Duration.ofSeconds(1)) < 0, field + " " + reply.elapsed());
        });
        assertEquals(0L, count("SELECT COUNT(*) FROM payment_gateway_events"));
        assertEquals("PENDING", payment(paymentId).get("status").asString());

        String withoutDeclineCode = "{\"eventId\":\"evt_ok\",\"type\":\"charge.declined\",\"chargeId\":\"ch_1\","
                + "\"merchantReference\":\"" + paymentId + "\",\"occurredAt\":\"2027-03-10T11:59:00Z\"}";
        assertEquals("APPLIED", webhook(withoutDeclineCode).text("outcome"));
    }

    @Test
    @DisplayName("AC-17: charge.succeeded — платёж SUCCEEDED, счёт PAID с paidAt события; charge.declined — FAILED, счёт OPEN")
    void appliesOutcomeEvents() {
        InvoiceRef invoice = openInvoice();
        String paymentId = pendingPayment(invoice);

        Response applied = webhook(chargeEvent("evt_1", "charge.succeeded", "ch_9", paymentId, "2027-03-10T11:59:00Z", null));

        assertEquals(200, applied.status());
        assertEquals(JSON.readTree("{\"eventId\":\"evt_1\",\"outcome\":\"APPLIED\"}"), applied.json());
        JsonNode paid = payment(paymentId);
        assertEquals("SUCCEEDED", paid.get("status").asString());
        assertEquals("ch_9", paid.get("chargeId").asString());
        assertEquals("2027-03-10T12:00:00Z", paid.get("updatedAt").asString());
        JsonNode paidInvoice = invoice(invoice.id());
        assertEquals("PAID", paidInvoice.get("status").asString());
        assertEquals("2027-03-10T11:59:00Z", paidInvoice.get("paidAt").asString());
        OutboxRow row = outbox(invoice.id()).get(0);
        assertEquals("INVOICE_PAID", row.eventType());
        assertEquals("2027-03-10T11:59:00Z", row.payload().get("paidAt").asString());
        assertEquals(List.of("PAYMENT_SUCCEEDED"), auditTypes("PAYMENT", paymentId));
        assertEquals(List.of("INVOICE_ISSUED", "INVOICE_PAID"), auditTypes("INVOICE", invoice.id()));

        InvoiceRef other = openInvoice();
        String declinedId = pendingPayment(other);
        assertEquals("APPLIED", webhook(chargeEvent("evt_2", "charge.declined", "ch_8", declinedId,
                "2027-03-10T11:59:00Z", "card_declined")).text("outcome"));
        JsonNode failed = payment(declinedId);
        assertEquals("FAILED", failed.get("status").asString());
        assertEquals("DECLINED:card_declined", failed.get("failureReason").asString());
        assertEquals("ch_8", failed.get("chargeId").asString());
        assertEquals("OPEN", invoice(other.id()).get("status").asString());
        assertEquals("PAYMENT_FAILED", outbox(declinedId).get(0).eventType());
    }

    @Test
    @Tag("risk-replay")
    @Tag("risk-state")
    @DisplayName("AC-18: повтор — DUPLICATE без изменений, неизвестный платёж — UNKNOWN_PAYMENT, закрытый — ALREADY_FINAL")
    void duplicateUnknownAndFinalEvents() {
        InvoiceRef invoice = openInvoice();
        String paymentId = pendingPayment(invoice);
        String evt1 = chargeEvent("evt_1", "charge.succeeded", "ch_9", paymentId, "2027-03-10T11:59:00Z", null);
        assertEquals("APPLIED", webhook(evt1).text("outcome"));
        JsonNode payment = payment(paymentId);
        JsonNode paidInvoice = invoice(invoice.id());
        int outboxRows = outbox().size();
        List<String> audit = auditTypes("PAYMENT", paymentId);

        assertEquals("DUPLICATE", webhook(evt1).text("outcome"));
        String evt2 = chargeEvent("evt_2", "charge.succeeded", "ch_9", "unknown-1", "2027-03-10T11:59:00Z", null);
        assertEquals("UNKNOWN_PAYMENT", webhook(evt2).text("outcome"));
        assertEquals("DUPLICATE", webhook(evt2).text("outcome"));
        String evt3 = chargeEvent("evt_3", "charge.declined", "ch_9", paymentId, "2027-03-10T11:59:30Z", "late");
        assertEquals("ALREADY_FINAL", webhook(evt3).text("outcome"));
        assertEquals("DUPLICATE", webhook(evt3).text("outcome"));

        assertEquals(payment, payment(paymentId));
        assertEquals(paidInvoice, invoice(invoice.id()));
        assertEquals(outboxRows, outbox().size());
        assertEquals(audit, auditTypes("PAYMENT", paymentId));
        assertEquals(3L, count("SELECT COUNT(*) FROM payment_gateway_events"));
    }

    @Test
    @Tag("risk-race")
    @Tag("risk-replay")
    @DisplayName("AC-19: параллельные доставки и сверка — статус меняется один раз, одна строка INVOICE_PAID и один PAYMENT_SUCCEEDED")
    void concurrentDeliveriesApplyOnce() throws Exception {
        InvoiceRef same = openInvoice();
        String samePayment = pendingPayment(same);
        String evt1 = chargeEvent("evt_1", "charge.succeeded", "ch_9", samePayment, "2027-03-10T11:59:00Z", null);
        List<Callable<Response>> identical = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            identical.add(() -> webhook(evt1));
        }
        assertOutcomes(concurrently(identical), Map.of("APPLIED", 1L, "DUPLICATE", 9L));
        assertAppliedOnce(same, samePayment);

        InvoiceRef distinct = openInvoice();
        String distinctPayment = pendingPayment(distinct);
        List<Callable<Response>> different = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            String body = chargeEvent("evt_d" + i, "charge.succeeded", "ch_" + i, distinctPayment,
                    "2027-03-10T11:59:00Z", null);
            different.add(() -> webhook(body));
        }
        assertOutcomes(concurrently(different), Map.of("APPLIED", 1L, "ALREADY_FINAL", 9L));
        assertAppliedOnce(distinct, distinctPayment);

        for (int round = 0; round < 5; round++) {
            clock.set(T0);
            InvoiceRef raced = openInvoice();
            String racedPayment = pendingPayment(raced);
            clock.set(T0.plus(Duration.ofMinutes(16)));
            STUB.always(CHARGE_STATUS, Reply.of(200, "{\"chargeId\":\"ch_7\",\"status\":\"SUCCEEDED\",\"declineCode\":null}"));
            String body = chargeEvent("evt_r" + round, "charge.succeeded", "ch_9", racedPayment, "2027-03-10T12:15:00Z", null);
            List<Response> replies = concurrently(List.of(() -> webhook(body), this::reconcile));
            assertTrue(replies.stream().noneMatch(Response::isServerError), replies.toString());
            int webhookApplied = "APPLIED".equals(replies.get(0).text("outcome")) ? 1 : 0;
            assertEquals(1, webhookApplied + replies.get(1).json().get("succeeded").asInt(), replies.toString());
            assertAppliedOnce(raced, racedPayment);
        }
    }

    private void assertAppliedOnce(InvoiceRef invoice, String paymentId) {
        assertEquals("SUCCEEDED", payment(paymentId).get("status").asString());
        assertEquals("PAID", invoice(invoice.id()).get("status").asString());
        assertEquals(1, outbox(invoice.id()).stream().filter(r -> r.eventType().equals("INVOICE_PAID")).count());
        assertEquals(List.of("PAYMENT_SUCCEEDED"), auditTypes("PAYMENT", paymentId));
        assertEquals(List.of("INVOICE_ISSUED", "INVOICE_PAID"), auditTypes("INVOICE", invoice.id()));
    }

    private static void assertOutcomes(List<Response> replies, Map<String, Long> expected) {
        assertTrue(replies.stream().allMatch(r -> r.status() == 200), replies.toString());
        assertEquals(expected, replies.stream().collect(Collectors.groupingBy(r -> r.text("outcome"), Collectors.counting())));
    }
}
