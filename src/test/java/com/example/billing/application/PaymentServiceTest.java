package com.example.billing.application;

import static com.example.billing.application.FakePaymentGateway.chargeCompleted;
import static com.example.billing.application.FakePaymentGateway.rejected;
import static com.example.billing.application.FakePaymentGateway.unavailable;
import static com.example.billing.application.PaymentTestFixture.T0;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.adapter.web.PaymentApiViews.PaymentRequest;
import com.example.billing.adapter.web.PaymentApiViews.PaymentView;
import com.example.billing.adapter.web.PaymentController;
import com.example.billing.adapter.web.PaymentViewMapper;
import com.example.billing.domain.Invoice;
import com.example.billing.domain.InvoiceStatus;
import com.example.billing.domain.OutboxEvent;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentPolicy;
import com.example.billing.domain.PaymentStatus;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class PaymentServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    @DisplayName("AC-1: 201 SUCCEEDED — платёж SUCCEEDED, счёт PAID, outbox INVOICE_PAID и аудит одним шагом")
    void successfulChargePaysInvoice() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.openInvoice();

        PaymentWriteResult result = fx.payments.pay(new CreatePaymentCommand(invoice.id(), "pay-1"));

        Payment payment = result.payment();
        assertFalse(result.replayed());
        assertEquals(invoice.id(), payment.invoiceId());
        assertEquals(invoice.accountId(), payment.accountId());
        assertEquals("120.50", payment.amount().toString());
        assertEquals("0.00", payment.refundedAmount().toString());
        assertEquals(PaymentStatus.SUCCEEDED, payment.status());
        assertEquals("ch_1", payment.chargeId());
        assertNull(payment.failureReason());
        assertEquals(1, payment.attempts());
        assertEquals(T0, payment.createdAt());
        assertEquals(T0, payment.updatedAt());

        assertEquals(1, fx.gateway.charges.size());
        ChargeRequest sent = fx.gateway.charges.get(0);
        assertEquals(new ChargeRequest(payment.id(), invoice.id(), invoice.total()), sent);

        Invoice paid = fx.invoice(invoice.id());
        assertEquals(InvoiceStatus.PAID, paid.status());
        assertEquals(T0, paid.paidAt());

        List<OutboxEvent> events = fx.outboxRows.all();
        assertEquals(1, events.size());
        OutboxEvent event = events.get(0);
        assertEquals(List.of("INVOICE", invoice.id(), "INVOICE_PAID"),
                List.of(event.aggregateType(), event.aggregateId(), event.eventType()));
        assertEquals(T0, event.createdAt());
        assertEquals(json("{\"invoiceId\":\"" + invoice.id() + "\",\"accountId\":\"" + invoice.accountId()
                + "\",\"subscriptionId\":\"" + invoice.subscriptionId() + "\",\"paymentId\":\"" + payment.id()
                + "\",\"amount\":\"120.50\",\"paidAt\":\"2027-03-10T12:00:00Z\"}"), json(event.payload()));

        assertEquals(List.of("PAYMENT_SUCCEEDED"), fx.auditTypes("PAYMENT", payment.id()));
        assertEquals("invoiceId=" + invoice.id() + ",amount=120.50,chargeId=ch_1",
                fx.base.auditService.listByEntity("PAYMENT", payment.id()).get(0).payload());
        assertEquals(List.of("INVOICE_ISSUED", "INVOICE_PAID"), fx.auditTypes("INVOICE", invoice.id()));
        assertEquals("total=120.50", fx.base.auditService.listByEntity("INVOICE", invoice.id()).get(1).payload());
    }

    @Test
    @DisplayName("AC-4: 201 DECLINED — FAILED с DECLINED:<код>, счёт OPEN, outbox PAYMENT_FAILED; новая попытка проходит")
    void declinedChargeLeavesInvoiceOpen() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.openInvoice();
        fx.gateway.scriptCharges(chargeCompleted("ch_3", ChargeReply.Status.DECLINED, "insufficient_funds"));

        Payment declined = fx.payments.pay(new CreatePaymentCommand(invoice.id(), "pay-1")).payment();

        assertEquals(PaymentStatus.FAILED, declined.status());
        assertEquals("DECLINED:insufficient_funds", declined.failureReason());
        assertEquals("ch_3", declined.chargeId());
        assertEquals(1, declined.attempts());
        assertEquals(InvoiceStatus.OPEN, fx.invoice(invoice.id()).status());
        assertNull(fx.invoice(invoice.id()).paidAt());
        OutboxEvent failed = fx.outboxRows.all().get(0);
        assertEquals(List.of("PAYMENT", declined.id(), "PAYMENT_FAILED"),
                List.of(failed.aggregateType(), failed.aggregateId(), failed.eventType()));
        assertEquals(json("{\"paymentId\":\"" + declined.id() + "\",\"invoiceId\":\"" + invoice.id()
                + "\",\"reason\":\"DECLINED:insufficient_funds\"}"), json(failed.payload()));
        assertEquals(List.of(), fx.auditTypes("PAYMENT", declined.id()));

        Payment retried = fx.payments.pay(new CreatePaymentCommand(invoice.id(), "pay-2")).payment();
        assertEquals(PaymentStatus.SUCCEEDED, retried.status());
        assertEquals(InvoiceStatus.PAID, fx.invoice(invoice.id()).status());

        Invoice other = fx.openInvoice();
        fx.gateway.scriptCharges(chargeCompleted("ch_4", ChargeReply.Status.DECLINED, null));
        Payment withoutCode = fx.payments.pay(new CreatePaymentCommand(other.id(), "pay-1")).payment();
        assertEquals("DECLINED:", withoutCode.failureReason());
    }

    @ParameterizedTest(name = "AC-5: шлюз отвечает {0} — один вызов, FAILED GATEWAY_REJECTED:{0}")
    @ValueSource(ints = {400, 409, 422})
    @DisplayName("AC-5: 400, 409, 422 от шлюза — отказ без повторов")
    void rejectedChargeIsNotRetried(int httpStatus) {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.openInvoice();
        fx.gateway.alwaysCharge(rejected(httpStatus));

        PaymentWriteResult result = fx.payments.pay(new CreatePaymentCommand(invoice.id(), "pay-1"));

        assertEquals(1, fx.gateway.charges.size());
        assertEquals(List.of(), fx.sleeper.pauses);
        assertEquals(PaymentStatus.FAILED, result.payment().status());
        assertEquals("GATEWAY_REJECTED:" + httpStatus, result.payment().failureReason());
        assertNull(result.payment().chargeId());
        assertEquals(1, result.payment().attempts());
        assertEquals(InvoiceStatus.OPEN, fx.invoice(invoice.id()).status());
        OutboxEvent event = fx.outboxRows.all().get(0);
        assertEquals("PAYMENT_FAILED", event.eventType());
        assertEquals("GATEWAY_REJECTED:" + httpStatus, json(event.payload()).get("reason").asString());
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-7: временная ошибка на каждом вызове — max-attempts вызовов, 202 PENDING без chargeId; max-attempts 1 — один вызов")
    void exhaustedRetriesKeepPaymentPending() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.openInvoice();
        fx.gateway.alwaysCharge(unavailable());

        Payment pending = fx.payments.pay(new CreatePaymentCommand(invoice.id(), "pay-1")).payment();

        assertEquals(3, fx.gateway.charges.size());
        assertEquals(PaymentStatus.PENDING, pending.status());
        assertNull(pending.chargeId());
        assertNull(pending.failureReason());
        assertEquals(3, pending.attempts());
        assertEquals(InvoiceStatus.OPEN, fx.invoice(invoice.id()).status());
        assertEquals(List.of(), fx.outboxRows.all());
        assertEquals(HttpStatus.ACCEPTED, PaymentViewMapper.writeStatus(pending.status(), false));

        PaymentTestFixture single = new PaymentTestFixture().withRetry(1, Duration.ofMillis(200));
        Invoice another = single.openInvoice();
        single.gateway.alwaysCharge(unavailable());
        Payment once = single.payments.pay(new CreatePaymentCommand(another.id(), "pay-1")).payment();
        assertEquals(1, single.gateway.charges.size());
        assertEquals(1, once.attempts());
        assertEquals(PaymentStatus.PENDING, once.status());
    }

    @Test
    @Tag("risk-time")
    @DisplayName("AC-8: паузы initial-backoff × 2^(n−1) через порт ожидания, без часов и реального ожидания")
    void retryPausesDoubleThroughSleeperPort() {
        long started = System.nanoTime();
        PaymentTestFixture defaults = new PaymentTestFixture();
        Invoice invoice = defaults.openInvoice();
        defaults.gateway.alwaysCharge(unavailable());
        defaults.payments.pay(new CreatePaymentCommand(invoice.id(), "pay-1"));
        assertEquals(List.of(Duration.parse("PT0.2S"), Duration.parse("PT0.4S")), defaults.sleeper.pauses);
        assertEquals(T0, defaults.base.clock.instant());

        PaymentTestFixture five = new PaymentTestFixture().withRetry(5, Duration.parse("PT0.1S"));
        Invoice second = five.openInvoice();
        five.gateway.alwaysCharge(unavailable());
        five.payments.pay(new CreatePaymentCommand(second.id(), "pay-1"));
        assertEquals(List.of(Duration.parse("PT0.1S"), Duration.parse("PT0.2S"), Duration.parse("PT0.4S"),
                Duration.parse("PT0.8S")), five.sleeper.pauses);
        assertEquals(5, five.gateway.charges.size());

        PaymentTestFixture decided = new PaymentTestFixture().withRetry(5, Duration.parse("PT0.1S"));
        Invoice third = decided.openInvoice();
        decided.gateway.scriptCharges(unavailable(), unavailable(),
                chargeCompleted("ch_1", ChargeReply.Status.SUCCEEDED, null));
        Payment succeeded = decided.payments.pay(new CreatePaymentCommand(third.id(), "pay-1")).payment();
        assertEquals(3, succeeded.attempts());
        assertEquals(3, decided.gateway.charges.size());
        assertEquals(List.of(Duration.parse("PT0.1S"), Duration.parse("PT0.2S")), decided.sleeper.pauses);

        for (int code : new int[] {400, 409, 422}) {
            PaymentTestFixture refused = new PaymentTestFixture().withRetry(5, Duration.parse("PT0.1S"));
            Invoice fourth = refused.openInvoice();
            refused.gateway.scriptCharges(unavailable(), rejected(code));
            Payment failed = refused.payments.pay(new CreatePaymentCommand(fourth.id(), "pay-1")).payment();
            assertEquals(2, refused.gateway.charges.size());
            assertEquals(List.of(Duration.parse("PT0.1S")), refused.sleeper.pauses);
            assertEquals("GATEWAY_REJECTED:" + code, failed.failureReason());
        }

        PaymentTestFixture interrupted = new PaymentTestFixture();
        Invoice fifth = interrupted.openInvoice();
        interrupted.gateway.alwaysCharge(unavailable());
        interrupted.sleeper.interruptOnPause(1);
        Payment unknown = interrupted.payments.pay(new CreatePaymentCommand(fifth.id(), "pay-1")).payment();
        assertTrue(Thread.interrupted(), "interrupt flag is restored");
        assertEquals(1, interrupted.gateway.charges.size());
        assertEquals(1, unknown.attempts());
        assertEquals(PaymentStatus.PENDING, unknown.status());

        assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofSeconds(1)) < 0);
    }

    @Test
    @Tag("risk-replay")
    @DisplayName("AC-10: повтор ключа (и с пробелами) — 200 replayed, тот же платёж, без вызовов шлюза, outbox и аудита")
    void replayReturnsCurrentStateWithoutSideEffects() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.openInvoice();
        Payment first = fx.payments.pay(new CreatePaymentCommand(invoice.id(), "pay-1")).payment();
        int outboxBefore = fx.outboxRows.all().size();
        int auditBefore = fx.auditTypes("PAYMENT", first.id()).size() + fx.auditTypes("INVOICE", invoice.id()).size();

        for (String key : List.of("pay-1", " pay-1 ")) {
            PaymentWriteResult replay = fx.payments.pay(new CreatePaymentCommand(invoice.id(), key));
            assertTrue(replay.replayed());
            assertEquals(first.id(), replay.payment().id());
            assertEquals(PaymentStatus.SUCCEEDED, replay.payment().status());
            assertEquals(HttpStatus.OK, PaymentViewMapper.writeStatus(replay.payment().status(), replay.replayed()));
        }
        assertEquals(InvoiceStatus.PAID, fx.invoice(invoice.id()).status());
        assertEquals(1, fx.gateway.charges.size());
        assertEquals(outboxBefore, fx.outboxRows.all().size());
        assertEquals(auditBefore, fx.auditTypes("PAYMENT", first.id()).size() + fx.auditTypes("INVOICE", invoice.id()).size());

        Invoice other = fx.openInvoice();
        fx.gateway.scriptCharges(chargeCompleted("ch_3", ChargeReply.Status.DECLINED, "insufficient_funds"));
        Payment failed = fx.payments.pay(new CreatePaymentCommand(other.id(), "pay-1")).payment();
        PaymentWriteResult failedReplay = fx.payments.pay(new CreatePaymentCommand(other.id(), " pay-1 "));
        assertTrue(failedReplay.replayed());
        assertEquals(failed.id(), failedReplay.payment().id());
        assertEquals(PaymentStatus.FAILED, failedReplay.payment().status());
        assertEquals(2, fx.gateway.charges.size());
    }

    static Stream<Arguments> invalidPaymentInputs() {
        return Stream.of(
                Arguments.of("invoiceId с пробелом без ключа", "bad id", null, "invoiceId"),
                Arguments.of("invoiceId с пробелом и неверным ключом", "bad id", "bad key", "invoiceId"),
                Arguments.of("ключа нет", "S", null, "idempotencyKey"),
                Arguments.of("ключ пустой", "S", "", "idempotencyKey"),
                Arguments.of("ключ из пробелов", "S", "   ", "idempotencyKey"),
                Arguments.of("ключ из 65 символов", "S", "k".repeat(65), "idempotencyKey"),
                Arguments.of("ключ с пробелом внутри", "S", "bad key", "idempotencyKey")
        );
    }

    @ParameterizedTest(name = "AC-11: (а) {0} → 400 VALIDATION {3}")
    @MethodSource("invalidPaymentInputs")
    @Tag("risk-storage")
    @DisplayName("AC-11: (а) валидация invoiceId и idempotencyKey")
    void validationRefusesBeforeAnyWrite(String label, String invoiceId, String key, String field) {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.openInvoice();
        String target = "S".equals(invoiceId) ? invoice.id() : invoiceId;

        BillingException ex = assertThrows(BillingException.class,
                () -> fx.payments.pay(new CreatePaymentCommand(target, key)));

        assertEquals("VALIDATION", ex.code());
        assertEquals(field, ex.detail());
        assertEquals(0, fx.gateway.callCount());
        assertEquals(List.of(), fx.paymentRows.all());
    }

    @Test
    @Tag("risk-storage")
    @DisplayName("AC-11: (а) ключ из 64 символов проходит и хранится после trim")
    void sixtyFourCharacterKeyIsAccepted() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.openInvoice();
        String key = "k".repeat(64);

        Payment payment = fx.payments.pay(new CreatePaymentCommand(invoice.id(), "  " + key + " ")).payment();

        assertEquals(key, payment.idempotencyKey());
        assertEquals(PaymentStatus.SUCCEEDED, payment.status());
    }

    @Test
    @DisplayName("AC-11: (б) неизвестный счёт — 404 NOT_FOUND, с неверным ключом сначала 400 idempotencyKey")
    void unknownInvoiceIsNotFoundAfterValidation() {
        PaymentTestFixture fx = new PaymentTestFixture();

        BillingException missing = assertThrows(BillingException.class,
                () -> fx.payments.pay(new CreatePaymentCommand("inv-unknown", "pay-1")));
        assertEquals("NOT_FOUND", missing.code());
        assertEquals("inv-unknown", missing.detail());

        BillingException badKey = assertThrows(BillingException.class,
                () -> fx.payments.pay(new CreatePaymentCommand("inv-unknown", "bad key")));
        assertEquals("VALIDATION", badKey.code());
        assertEquals("idempotencyKey", badKey.detail());
        assertEquals(0, fx.gateway.callCount());
    }

    @Test
    @Tag("risk-state")
    @DisplayName("AC-11: (в)–(г) повтор проверяется раньше статуса; счёт PAID или VOID — 422 INVOICE_NOT_OPEN")
    void closedInvoiceIsRefusedAfterReplayCheck() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice paid = fx.openInvoice();
        fx.payments.pay(new CreatePaymentCommand(paid.id(), "pay-1"));
        assertTrue(fx.payments.pay(new CreatePaymentCommand(paid.id(), "pay-1")).replayed());

        BillingException paidRefusal = assertThrows(BillingException.class,
                () -> fx.payments.pay(new CreatePaymentCommand(paid.id(), "pay-2")));
        assertEquals("INVOICE_NOT_OPEN", paidRefusal.code());
        assertEquals("PAID", paidRefusal.detail());

        Invoice voided = fx.openInvoice();
        fx.base.invoiceService.voidInvoice(voided.id());
        BillingException voidRefusal = assertThrows(BillingException.class,
                () -> fx.payments.pay(new CreatePaymentCommand(voided.id(), "pay-1")));
        assertEquals("INVOICE_NOT_OPEN", voidRefusal.code());
        assertEquals("VOID", voidRefusal.detail());
        assertEquals(1, fx.gateway.charges.size());
        assertEquals(1, fx.paymentRows.all().size());
    }

    @Test
    @Tag("risk-state")
    @DisplayName("AC-11: (д) платёж PENDING с другим ключом — 409 PAYMENT_IN_PROGRESS с его id")
    void secondPaymentWhilePendingIsRefused() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.openInvoice();
        fx.gateway.alwaysCharge(chargeCompleted("ch_2", ChargeReply.Status.PENDING, null));
        Payment pending = fx.payments.pay(new CreatePaymentCommand(invoice.id(), "pay-1")).payment();

        BillingException ex = assertThrows(BillingException.class,
                () -> fx.payments.pay(new CreatePaymentCommand(invoice.id(), "pay-2")));

        assertEquals("PAYMENT_IN_PROGRESS", ex.code());
        assertEquals(pending.id(), ex.detail());
        assertEquals(1, fx.gateway.charges.size());
        assertEquals(1, fx.paymentRows.all().size());
    }

    @Test
    @Tag("risk-contract")
    @Tag("risk-state")
    @DisplayName("AC-13: ручные pay и void при платеже PENDING — 409, без PENDING — как раньше, без строк outbox")
    void manualTransitionsAreBlockedWhilePaymentPending() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice withPending = fx.openInvoice();
        fx.gateway.alwaysCharge(chargeCompleted("ch_2", ChargeReply.Status.PENDING, null));
        Payment pending = fx.payments.pay(new CreatePaymentCommand(withPending.id(), "pay-1")).payment();

        BillingException pay = assertThrows(BillingException.class, () -> fx.base.invoiceService.pay(withPending.id()));
        assertEquals("PAYMENT_IN_PROGRESS", pay.code());
        assertEquals(pending.id(), pay.detail());
        BillingException voided = assertThrows(BillingException.class,
                () -> fx.base.invoiceService.voidInvoice(withPending.id()));
        assertEquals("PAYMENT_IN_PROGRESS", voided.code());
        assertEquals(pending.id(), voided.detail());
        assertEquals(InvoiceStatus.OPEN, fx.invoice(withPending.id()).status());
        assertEquals(List.of("INVOICE_ISSUED"), fx.auditTypes("INVOICE", withPending.id()));

        Invoice plain = fx.openInvoice();
        fx.base.setNow(T0.plus(Duration.ofHours(1)));
        Invoice manual = fx.base.invoiceService.pay(plain.id());
        assertEquals(InvoiceStatus.PAID, manual.status());
        assertEquals(T0.plus(Duration.ofHours(1)), manual.paidAt());
        BillingException again = assertThrows(BillingException.class, () -> fx.base.invoiceService.pay(plain.id()));
        assertEquals("INVOICE_NOT_OPEN", again.code());

        Invoice onlyFailed = fx.openInvoice();
        fx.gateway.alwaysCharge(rejected(422));
        fx.payments.pay(new CreatePaymentCommand(onlyFailed.id(), "pay-1"));
        assertEquals(InvoiceStatus.VOID, fx.base.invoiceService.voidInvoice(onlyFailed.id()).status());

        assertTrue(fx.outboxRows.all().stream().noneMatch(e -> e.eventType().equals("INVOICE_PAID")));
    }

    @Test
    @Tag("risk-race")
    @Tag("risk-state")
    @DisplayName("AC-37: шаг итога платежа нашёл запись закрытой — не пишет счёт, outbox и аудит, отвечает текущим состоянием 201")
    void conditionalTransitionLosesToConcurrentClose() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.openInvoice();
        fx.gateway.onCharge(request -> {
            Payment current = fx.paymentRows.findById(request.paymentId()).orElseThrow();
            fx.paymentRows.simulateClosedConcurrently(PaymentPolicy.failed(
                    current, "ch_hook", "DECLINED:card_declined", null, T0));
        });
        PaymentController controller = new PaymentController(fx.payments);

        ResponseEntity<PaymentView> response = controller.pay(invoice.id(), new PaymentRequest("pay-1"));

        assertEquals(HttpStatus.CREATED, response.getStatusCode());
        assertEquals("FAILED", response.getBody().status());
        assertEquals("DECLINED:card_declined", response.getBody().failureReason());
        assertEquals("ch_hook", response.getBody().chargeId());
        assertFalse(response.getBody().replayed());
        assertEquals(InvoiceStatus.OPEN, fx.invoice(invoice.id()).status());
        assertEquals(List.of(), fx.outboxRows.all());
        assertEquals(List.of(), fx.auditTypes("PAYMENT", response.getBody().id()));
        assertEquals(List.of("INVOICE_ISSUED"), fx.auditTypes("INVOICE", invoice.id()));
    }

    private static JsonNode json(String text) {
        return JSON.readTree(text);
    }
}
