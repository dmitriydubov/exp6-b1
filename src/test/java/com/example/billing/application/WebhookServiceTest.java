package com.example.billing.application;

import static com.example.billing.application.FakePaymentGateway.chargeCompleted;
import static com.example.billing.application.PaymentTestFixture.SECRET;
import static com.example.billing.application.PaymentTestFixture.T0;
import static com.example.billing.application.PaymentTestFixture.T0_EPOCH_SECONDS;
import static com.example.billing.application.PaymentTestFixture.chargeEvent;
import static com.example.billing.application.PaymentTestFixture.hmac;
import static com.example.billing.application.PaymentTestFixture.signatureHeader;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.adapter.outbox.LoggingEventPublisher;
import com.example.billing.adapter.web.ApiExceptionHandler;
import com.example.billing.adapter.web.ApiViews.ErrorView;
import com.example.billing.adapter.web.PaymentApiViews.WebhookAckView;
import com.example.billing.adapter.web.PaymentWebhookController;
import com.example.billing.config.GatewayProperties;
import com.example.billing.domain.Invoice;
import com.example.billing.domain.InvoiceStatus;
import com.example.billing.domain.OutboxEvent;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentPolicy;
import com.example.billing.domain.PaymentStatus;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

class WebhookServiceTest {

    static final String VECTOR_BODY = "{\"eventId\":\"evt_1\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_1\","
            + "\"merchantReference\":\"pay-1\",\"occurredAt\":\"2027-03-10T11:59:00Z\",\"declineCode\":null}";
    static final String VECTOR_SIGNATURE = "d453ef16060432e0a868a51533d1470ffe5ead7d75d6c9288fefd477a508e01e";

    private final PaymentTestFixture fx = new PaymentTestFixture();
    private final WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(
            new WebhookSettings(SECRET, Duration.ofMinutes(5)), fx.base.clock);

    @Test
    @Tag("risk-time")
    @Tag("risk-input-cost")
    @DisplayName("AC-14: подпись — формат заголовка, окно времени, HMAC; после 401 ничего не меняется")
    void verifiesHeaderFormatWindowAndHmac() {
        byte[] body = VECTOR_BODY.getBytes(StandardCharsets.UTF_8);
        String hex = hmac(SECRET, T0_EPOCH_SECONDS + "." + VECTOR_BODY);
        List<String> malformed = new ArrayList<>(List.of("garbage", "t=abc,v1=" + hex, "v1=" + hex + ",t=" + T0_EPOCH_SECONDS,
                "t=" + T0_EPOCH_SECONDS, "t=" + T0_EPOCH_SECONDS + ",v1=", "t=" + T0_EPOCH_SECONDS + ", v1=" + hex,
                "t=1234567890123456789,v1=" + hex, "t=" + T0_EPOCH_SECONDS + ",v1=" + "a".repeat(129)));
        malformed.add(null);
        for (String header : malformed) {
            assertRefused(() -> verifier.verify(header, body), "INVALID_SIGNATURE", "Gateway-Signature");
        }
        long started = System.nanoTime();
        assertRefused(() -> verifier.verify("t=" + "1".repeat(3998), body), "INVALID_SIGNATURE", "Gateway-Signature");
        assertRefused(() -> verifier.verify("t=1,v1=" + "a,".repeat(1996), body), "INVALID_SIGNATURE", "Gateway-Signature");
        assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofSeconds(1)) < 0);

        for (long t : new long[] {1_804_679_699L, 1_804_680_301L, 999_999_999_999_999_999L}) {
            assertRefused(() -> verifier.verify(signatureHeader(t, VECTOR_BODY), body), "STALE_SIGNATURE", "t");
        }
        assertRefused(() -> verifier.verify("t=1804679699,v1=" + "0".repeat(64), body), "STALE_SIGNATURE", "t");
        for (long t : new long[] {1_804_679_700L, 1_804_680_300L}) {
            verifier.verify(signatureHeader(t, VECTOR_BODY), body);
        }

        String otherSecret = "t=" + T0_EPOCH_SECONDS + ",v1=" + hmac("other-secret", T0_EPOCH_SECONDS + "." + VECTOR_BODY);
        assertRefused(() -> verifier.verify(otherSecret, body), "INVALID_SIGNATURE", "v1");
        byte[] tampered = VECTOR_BODY.replace("ch_1", "ch_2").getBytes(StandardCharsets.UTF_8);
        assertRefused(() -> verifier.verify("t=" + T0_EPOCH_SECONDS + ",v1=" + hex, tampered), "INVALID_SIGNATURE", "v1");
        String upper = "t=" + T0_EPOCH_SECONDS + ",v1=" + hex.toUpperCase();
        assertRefused(() -> verifier.verify(upper, body), "INVALID_SIGNATURE", "v1");

        Payment pending = vectorPayment();
        assertRefused(() -> fx.webhooks.handle(null, "not json".getBytes(StandardCharsets.UTF_8)),
                "INVALID_SIGNATURE", "Gateway-Signature");
        assertRefused(() -> fx.webhooks.handle(upper, body), "INVALID_SIGNATURE", "v1");
        assertEquals(List.of(), fx.gatewayEventRows.all());
        assertEquals(PaymentStatus.PENDING, fx.payments.getById(pending.id()).status());
        assertEquals(WebhookOutcome.APPLIED, fx.webhooks.handle("t=" + T0_EPOCH_SECONDS + ",v1=" + hex, body).outcome());
    }

    @Test
    @DisplayName("AC-15: вектор подписи принят, подпись — над сырыми байтами тела, а не над его разбором")
    void signatureCoversRawBytes() {
        byte[] body = VECTOR_BODY.getBytes(StandardCharsets.UTF_8);
        assertEquals(146, body.length);
        assertEquals(VECTOR_SIGNATURE, verifier.sign("1804680000", body));
        verifier.verify("t=1804680000,v1=" + VECTOR_SIGNATURE, body);
        String oneDigitChanged = "t=1804680000,v1=" + VECTOR_SIGNATURE.replaceFirst("d453", "d454");
        assertRefused(() -> verifier.verify(oneDigitChanged, body), "INVALID_SIGNATURE", "v1");

        vectorPayment();
        assertEquals(WebhookOutcome.APPLIED, fx.webhooks.handle("t=1804680000,v1=" + VECTOR_SIGNATURE, body).outcome());

        Payment second = pendingPayment();
        String pretty = "{\n  \"type\" : \"charge.succeeded\",\n  \"merchantReference\" : \"" + second.id()
                + "\",\n  \"eventId\" : \"evt_2\",\n  \"occurredAt\" : \"2027-03-10T11:59:00Z\",\n  \"chargeId\" : \"ch_2\"\n}";
        String compact = chargeEvent("evt_2", "charge.succeeded", "ch_2", second.id(), "2027-03-10T11:59:00Z", null);
        assertRefused(() -> fx.webhooks.handle(signatureHeader(T0_EPOCH_SECONDS, compact),
                pretty.getBytes(StandardCharsets.UTF_8)), "INVALID_SIGNATURE", "v1");
        assertEquals(WebhookOutcome.APPLIED, fx.webhooks.handle(signatureHeader(T0_EPOCH_SECONDS, pretty),
                pretty.getBytes(StandardCharsets.UTF_8)).outcome());
    }

    @Test
    @Tag("risk-storage")
    @Tag("risk-input-cost")
    @DisplayName("AC-16: тело после подписи — не объект → body, первое отсутствующее поле, type, occurredAt, длина eventId")
    void validatesBodyAfterSignature() {
        Payment pending = pendingPayment();
        String id = pending.id();
        assertInvalid("not json", "body");
        assertInvalid("[]", "body");
        assertInvalid("", "body");
        assertInvalid("\"text\"", "body");
        assertInvalid("{\"occurredAt\":\"2027-03-10T11:59:00Z\"}", "eventId");
        assertInvalid("{\"eventId\":\"\",\"type\":\"charge.succeeded\"}", "eventId");
        assertInvalid("{\"eventId\":7,\"type\":\"charge.succeeded\"}", "eventId");
        assertInvalid("{\"eventId\":\"evt_1\",\"chargeId\":\"ch_1\"}", "type");
        assertInvalid("{\"eventId\":\"evt_1\",\"type\":\"charge.succeeded\"}", "chargeId");
        assertInvalid("{\"eventId\":\"evt_1\",\"type\":\"charge.succeeded\",\"chargeId\":\"  \"}", "chargeId");
        assertInvalid("{\"eventId\":\"evt_1\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_1\"}", "merchantReference");
        assertInvalid("{\"eventId\":\"evt_1\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_1\",\"merchantReference\":\""
                + id + "\"}", "occurredAt");
        assertInvalid(chargeEvent("evt_1", "charge.refunded", "ch_1", id, "2027-03-10T11:59:00Z", null), "type");
        assertInvalid(chargeEvent("evt_1", "charge.succeeded", "ch_1", id, "2027-03-10", null), "occurredAt");
        long started = System.nanoTime();
        assertInvalid(chargeEvent("evt_1", "charge.succeeded", "ch_1", id, "2".repeat(10_000), null), "occurredAt");
        assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofSeconds(1)) < 0);
        assertInvalid(chargeEvent("e".repeat(201), "charge.succeeded", "ch_1", id, "2027-03-10T11:59:00Z", null), "eventId");
        assertInvalid(chargeEvent("evt_1", "charge.declined", "ch_1", id, "2027-03-10T11:59:00Z", "d".repeat(201)),
                "declineCode");
        assertEquals(List.of(), fx.gatewayEventRows.all());

        String noDeclineCode = "{\"eventId\":\"" + "e".repeat(200) + "\",\"type\":\"charge.declined\",\"chargeId\":\"ch_1\","
                + "\"merchantReference\":\"" + id + "\",\"occurredAt\":\"2027-03-10T11:59:00Z\",\"extra\":[1,2]}";
        assertEquals(WebhookOutcome.APPLIED, fx.deliver(noDeclineCode).outcome());
        assertEquals("DECLINED:", fx.payments.getById(id).failureReason());
    }

    @Test
    @DisplayName("AC-17: charge.succeeded и charge.declined применяются к платежу PENDING как ответ шлюза")
    void appliesChargeOutcomeEvents() {
        Payment succeeded = pendingPayment();
        Invoice invoice = fx.invoice(succeeded.invoiceId());

        WebhookResult applied = fx.deliver(chargeEvent("evt_1", "charge.succeeded", "ch_9", succeeded.id(),
                "2027-03-10T11:59:00Z", null));

        assertEquals(new WebhookResult("evt_1", WebhookOutcome.APPLIED), applied);
        Payment paid = fx.payments.getById(succeeded.id());
        assertEquals(PaymentStatus.SUCCEEDED, paid.status());
        assertEquals("ch_9", paid.chargeId());
        assertEquals(T0, paid.updatedAt());
        Invoice paidInvoice = fx.invoice(invoice.id());
        assertEquals(InvoiceStatus.PAID, paidInvoice.status());
        assertEquals(Instant.parse("2027-03-10T11:59:00Z"), paidInvoice.paidAt());
        OutboxEvent invoicePaid = fx.outboxRows.byAggregate(invoice.id()).get(0);
        assertEquals("INVOICE_PAID", invoicePaid.eventType());
        assertTrue(invoicePaid.payload().contains("\"paidAt\":\"2027-03-10T11:59:00Z\""));
        assertEquals(List.of("PAYMENT_SUCCEEDED"), fx.auditTypes("PAYMENT", paid.id()));
        assertEquals(List.of("INVOICE_ISSUED", "INVOICE_PAID"), fx.auditTypes("INVOICE", invoice.id()));

        Payment declined = pendingPayment();
        assertEquals(WebhookOutcome.APPLIED, fx.deliver(chargeEvent("evt_2", "charge.declined", "ch_8", declined.id(),
                "2027-03-10T11:59:00Z", "card_declined")).outcome());
        Payment failed = fx.payments.getById(declined.id());
        assertEquals(PaymentStatus.FAILED, failed.status());
        assertEquals("DECLINED:card_declined", failed.failureReason());
        assertEquals("ch_8", failed.chargeId());
        assertEquals(InvoiceStatus.OPEN, fx.invoice(declined.invoiceId()).status());
        assertEquals("PAYMENT_FAILED", fx.outboxRows.byAggregate(declined.id()).get(0).eventType());
    }

    @Test
    @Tag("risk-replay")
    @Tag("risk-state")
    @DisplayName("AC-18: повтор события — DUPLICATE, неизвестный платёж — UNKNOWN_PAYMENT, закрытый — ALREADY_FINAL")
    void classifiesRepeatedUnknownAndFinalEvents() {
        Payment payment = pendingPayment();
        String evt1 = chargeEvent("evt_1", "charge.succeeded", "ch_9", payment.id(), "2027-03-10T11:59:00Z", null);
        assertEquals(WebhookOutcome.APPLIED, fx.deliver(evt1).outcome());
        Payment after = fx.payments.getById(payment.id());
        int outbox = fx.outboxRows.all().size();
        int audit = fx.auditTypes("PAYMENT", payment.id()).size() + fx.auditTypes("INVOICE", payment.invoiceId()).size();

        assertEquals(WebhookOutcome.DUPLICATE, fx.deliver(evt1).outcome());
        String evt2 = chargeEvent("evt_2", "charge.succeeded", "ch_9", "unknown-1", "2027-03-10T11:59:00Z", null);
        assertEquals(WebhookOutcome.UNKNOWN_PAYMENT, fx.deliver(evt2).outcome());
        assertEquals(WebhookOutcome.DUPLICATE, fx.deliver(evt2).outcome());
        String evt3 = chargeEvent("evt_3", "charge.declined", "ch_7", payment.id(), "2027-03-10T11:59:30Z", "late");
        assertEquals(WebhookOutcome.ALREADY_FINAL, fx.deliver(evt3).outcome());
        assertEquals(WebhookOutcome.DUPLICATE, fx.deliver(evt3).outcome());

        assertEquals(after, fx.payments.getById(payment.id()));
        assertEquals(InvoiceStatus.PAID, fx.invoice(payment.invoiceId()).status());
        assertEquals(outbox, fx.outboxRows.all().size());
        assertEquals(audit, fx.auditTypes("PAYMENT", payment.id()).size() + fx.auditTypes("INVOICE", payment.invoiceId()).size());
        assertEquals(3, fx.gatewayEventRows.all().size());
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    @DisplayName("AC-41: секрет и подпись не попадают в логи, исключения, ответы, аудит и outbox")
    void secretAndSignatureNeverLeak(CapturedOutput output) {
        Payment payment = pendingPayment();
        String body = chargeEvent("evt_1", "charge.succeeded", "ch_9", payment.id(), "2027-03-10T11:59:00Z", null);
        String signature = hmac(SECRET, T0_EPOCH_SECONDS + "." + body);
        String header = "t=" + T0_EPOCH_SECONDS + ",v1=" + signature;
        ApiExceptionHandler handler = new ApiExceptionHandler();
        PaymentWebhookController controller = new PaymentWebhookController(fx.webhooks);
        List<String> texts = new ArrayList<>();

        for (String bad : List.of(header.toUpperCase(), "t=1,v1=" + signature, "garbage " + signature,
                "t=" + T0_EPOCH_SECONDS + ",v1=" + signature + "0")) {
            BillingException ex = assertThrows(BillingException.class,
                    () -> controller.receive(bad, body.getBytes(StandardCharsets.UTF_8)));
            ResponseEntity<ErrorView> response = handler.handleBilling(ex);
            assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
            assertTrue(List.of("Gateway-Signature", "t", "v1").contains(response.getBody().detail()));
            texts.add(ex.getMessage());
            texts.add(ex.toString());
            texts.add(response.getBody().toString());
        }
        WebhookAckView ack = controller.receive(header, body.getBytes(StandardCharsets.UTF_8));
        texts.add(ack.toString());
        new OutboxRelay(fx.outbox, new LoggingEventPublisher()).publishPending();
        fx.outboxRows.all().forEach(e -> texts.add(e.payload()));
        fx.base.auditService.listByEntity("PAYMENT", payment.id()).forEach(e -> texts.add(e.payload()));
        fx.base.auditService.listByEntity("INVOICE", payment.invoiceId()).forEach(e -> texts.add(e.payload()));
        texts.add(new WebhookSettings(SECRET, Duration.ofMinutes(5)).toString());
        texts.add(new GatewayProperties("http://localhost:8099", Duration.ofSeconds(1), Duration.ofSeconds(2), 3,
                Duration.ofMillis(200), "USD", SECRET, Duration.ofMinutes(5)).toString());
        texts.add(output.getAll());

        assertTrue(output.getAll().contains("INVOICE_PAID"), "publication was logged");
        for (String text : texts) {
            assertFalse(text.contains(SECRET), text);
            assertFalse(text.contains(signature), text);
            assertFalse(text.contains(signature.toUpperCase()), text);
        }
    }

    /**
     * PENDING payment with the id {@code pay-1} used as merchant reference by the signature vector of the task card.
     */
    private Payment vectorPayment() {
        Payment payment = PaymentPolicy.newPending("pay-1", fx.openInvoice(), "pay-1", T0);
        fx.paymentRows.put(payment);
        return payment;
    }

    /**
     * PENDING payment after a {@code 201 PENDING} answer of the gateway.
     */
    private Payment pendingPayment() {
        Invoice invoice = fx.openInvoice();
        fx.gateway.scriptCharges(chargeCompleted("ch_2", ChargeReply.Status.PENDING, null));
        return fx.payments.pay(new CreatePaymentCommand(invoice.id(), "pay-1")).payment();
    }

    private void assertInvalid(String body, String field) {
        BillingException ex = assertThrows(BillingException.class, () -> fx.deliver(body));
        assertEquals("VALIDATION", ex.code(), body);
        assertEquals(field, ex.detail(), body);
    }

    private static void assertRefused(Runnable call, String code, String detail) {
        BillingException ex = assertThrows(BillingException.class, call::run);
        assertEquals(BillingException.Kind.UNAUTHORIZED, ex.kind());
        assertEquals(code, ex.code());
        assertEquals(detail, ex.detail());
    }
}
