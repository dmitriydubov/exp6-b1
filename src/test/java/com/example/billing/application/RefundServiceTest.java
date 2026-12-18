package com.example.billing.application;

import static com.example.billing.application.FakePaymentGateway.chargeCompleted;
import static com.example.billing.application.FakePaymentGateway.refundCompleted;
import static com.example.billing.application.FakePaymentGateway.rejected;
import static com.example.billing.application.FakePaymentGateway.unavailable;
import static com.example.billing.application.PaymentTestFixture.T0;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.adapter.web.PaymentApiViews.RefundView;
import com.example.billing.adapter.web.RefundController;
import com.example.billing.domain.Invoice;
import com.example.billing.domain.InvoiceStatus;
import com.example.billing.domain.Money;
import com.example.billing.domain.OutboxEvent;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentPolicy;
import com.example.billing.domain.PaymentStatus;
import com.example.billing.domain.Refund;
import com.example.billing.domain.RefundStatus;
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
import tools.jackson.databind.json.JsonMapper;

class RefundServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    @Tag("risk-money")
    @DisplayName("AC-23: частичный возврат — SUCCEEDED, refundedAmount растёт, PARTIALLY_REFUNDED → REFUNDED, outbox и аудит")
    void partialRefundsAccumulateUpToPaymentAmount() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Payment payment = paidPayment(fx);

        RefundWriteResult first = fx.refunds.refund(new CreateRefundCommand(payment.id(), "ref-1", "30.00"));

        Refund refund = first.refund();
        assertFalse(first.replayed());
        assertEquals(payment.id(), refund.paymentId());
        assertEquals("30.00", refund.amount().toString());
        assertEquals(RefundStatus.SUCCEEDED, refund.status());
        assertEquals("re_1", refund.gatewayRefundId());
        assertNull(refund.failureReason());
        assertEquals(T0, refund.createdAt());
        assertEquals(T0, refund.updatedAt());
        assertEquals(List.of(new RefundRequest(refund.id(), "ch_1", Money.parse("30.00"))), fx.gateway.refunds);

        Payment afterFirst = fx.payments.getById(payment.id());
        assertEquals("30.00", afterFirst.refundedAmount().toString());
        assertEquals(PaymentStatus.PARTIALLY_REFUNDED, afterFirst.status());
        OutboxEvent refunded = fx.outboxRows.byAggregate(payment.id()).get(0);
        assertEquals(List.of("PAYMENT", "PAYMENT_REFUNDED"), List.of(refunded.aggregateType(), refunded.eventType()));
        assertEquals(JSON.readTree("{\"paymentId\":\"" + payment.id() + "\",\"refundId\":\"" + refund.id()
                + "\",\"amount\":\"30.00\",\"refundedTotal\":\"30.00\"}"), JSON.readTree(refunded.payload()));
        assertEquals(List.of("PAYMENT_SUCCEEDED", "PAYMENT_REFUNDED"), fx.auditTypes("PAYMENT", payment.id()));
        assertEquals("refundId=" + refund.id() + ",amount=30.00,refundedTotal=30.00",
                fx.base.auditService.listByEntity("PAYMENT", payment.id()).get(1).payload());
        assertEquals(InvoiceStatus.PAID, fx.invoice(payment.invoiceId()).status());

        Refund second = fx.refunds.refund(new CreateRefundCommand(payment.id(), "ref-2", "90.50")).refund();
        Payment full = fx.payments.getById(payment.id());
        assertEquals(PaymentStatus.REFUNDED, full.status());
        assertEquals("120.50", full.refundedAmount().toString());
        OutboxEvent last = fx.outboxRows.byAggregate(payment.id()).get(1);
        assertEquals("120.50", JSON.readTree(last.payload()).get("refundedTotal").asString());
        assertEquals(second.id(), JSON.readTree(last.payload()).get("refundId").asString());

        BillingException closed = assertThrows(BillingException.class,
                () -> fx.refunds.refund(new CreateRefundCommand(payment.id(), "ref-3", "0.01")));
        assertEquals("PAYMENT_NOT_REFUNDABLE", closed.code());
        assertEquals("REFUNDED", closed.detail());
        assertEquals(InvoiceStatus.PAID, fx.invoice(payment.invoiceId()).status());
    }

    @Test
    @DisplayName("AC-24: ответы шлюза на возврат — FAILED, отказ 4xx без повторов, повтор после 503, исчерпанные повторы → PENDING")
    void refundGatewayAnswersAreClassified() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Payment payment = paidPayment(fx);

        fx.gateway.scriptRefunds(refundCompleted("re_2", RefundReply.Status.FAILED));
        Refund failed = fx.refunds.refund(new CreateRefundCommand(payment.id(), "ref-f", "30.00")).refund();
        assertEquals(RefundStatus.FAILED, failed.status());
        assertEquals("FAILED", failed.failureReason());
        assertEquals("re_2", failed.gatewayRefundId());
        assertUnchanged(fx, payment);

        for (int code : new int[] {400, 409, 422}) {
            int callsBefore = fx.gateway.refunds.size();
            fx.gateway.scriptRefunds(rejected(code));
            Refund rejectedRefund = fx.refunds.refund(new CreateRefundCommand(payment.id(), "ref-" + code, "30.00")).refund();
            assertEquals(callsBefore + 1, fx.gateway.refunds.size());
            assertEquals(RefundStatus.FAILED, rejectedRefund.status());
            assertEquals("GATEWAY_REJECTED:" + code, rejectedRefund.failureReason());
            assertUnchanged(fx, payment);
        }

        int callsBefore = fx.gateway.refunds.size();
        fx.gateway.scriptRefunds(unavailable(), refundCompleted("re_3", RefundReply.Status.SUCCEEDED));
        Refund retried = fx.refunds.refund(new CreateRefundCommand(payment.id(), "ref-retry", "30.00")).refund();
        assertEquals(RefundStatus.SUCCEEDED, retried.status());
        List<RefundRequest> retryCalls = fx.gateway.refunds.subList(callsBefore, fx.gateway.refunds.size());
        assertEquals(2, retryCalls.size());
        assertEquals(retryCalls.get(0), retryCalls.get(1));
        assertEquals(retried.id(), retryCalls.get(0).refundId());

        callsBefore = fx.gateway.refunds.size();
        fx.gateway.alwaysRefund(unavailable());
        RefundWriteResult pending = fx.refunds.refund(new CreateRefundCommand(payment.id(), "ref-down", "30.00"));
        assertEquals(callsBefore + 3, fx.gateway.refunds.size());
        assertEquals(RefundStatus.PENDING, pending.refund().status());
        assertEquals(HttpStatus.ACCEPTED,
                com.example.billing.adapter.web.PaymentViewMapper.writeStatus(pending.refund().status(), false));
        assertEquals("30.00", fx.payments.getById(payment.id()).refundedAmount().toString());
    }

    @Test
    @Tag("risk-replay")
    @DisplayName("AC-25: повтор возврата — сумма сравнивается как Money, другая сумма → 409, повтор раньше статуса платежа")
    void refundReplayIsCheckedBeforePaymentStatus() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Payment payment = paidPayment(fx);
        Refund first = fx.refunds.refund(new CreateRefundCommand(payment.id(), "ref-1", "30.00")).refund();

        for (String amount : List.of("30.00", "30")) {
            RefundWriteResult replay = fx.refunds.refund(new CreateRefundCommand(payment.id(), " ref-1 ", amount));
            assertTrue(replay.replayed());
            assertEquals(first.id(), replay.refund().id());
        }
        assertEquals(1, fx.gateway.refunds.size());

        BillingException conflict = assertThrows(BillingException.class,
                () -> fx.refunds.refund(new CreateRefundCommand(payment.id(), "ref-1", "31.00")));
        assertEquals("IDEMPOTENCY_CONFLICT", conflict.code());
        assertEquals("ref-1", conflict.detail());

        fx.refunds.refund(new CreateRefundCommand(payment.id(), "ref-2", "90.50"));
        assertEquals(PaymentStatus.REFUNDED, fx.payments.getById(payment.id()).status());
        RefundWriteResult afterRefunded = fx.refunds.refund(new CreateRefundCommand(payment.id(), "ref-1", "30.00"));
        assertTrue(afterRefunded.replayed());
        assertEquals(2, fx.gateway.refunds.size());
    }

    static Stream<Arguments> invalidRefundInputs() {
        return Stream.of(
                Arguments.of("paymentId с пробелом", "bad id", "ref-1", "30.00", "paymentId"),
                Arguments.of("ключа нет", "P", null, "30.00", "idempotencyKey"),
                Arguments.of("ключ из пробелов", "P", "   ", "30.00", "idempotencyKey"),
                Arguments.of("ключ из 65 символов", "P", "k".repeat(65), "30.00", "idempotencyKey"),
                Arguments.of("ключ с пробелом", "P", "bad key", "30.00", "idempotencyKey"),
                Arguments.of("суммы нет", "P", "ref-1", null, "amount"),
                Arguments.of("сумма 0.00", "P", "ref-1", "0.00", "amount"),
                Arguments.of("сумма -1.00", "P", "ref-1", "-1.00", "amount"),
                Arguments.of("три знака", "P", "ref-1", "30.001", "amount"),
                Arguments.of("не число", "P", "ref-1", "abc", "amount"),
                Arguments.of("1E+20000000", "P", "ref-1", "1E+20000000", "amount"),
                Arguments.of("13 цифр целой части", "P", "ref-1", "1000000000000.00", "amount"),
                Arguments.of("65 символов", "P", "ref-1", "1" + "0".repeat(64), "amount")
        );
    }

    @ParameterizedTest(name = "AC-26: (а) {0} → 400 VALIDATION {4}")
    @MethodSource("invalidRefundInputs")
    @Tag("risk-storage")
    @Tag("risk-input-cost")
    @Tag("risk-money")
    @DisplayName("AC-26: (а) валидация paymentId, idempotencyKey, amount")
    void refundValidationRefusesBeforeAnyWrite(String label, String paymentId, String key, String amount, String field) {
        PaymentTestFixture fx = new PaymentTestFixture();
        Payment payment = paidPayment(fx);
        String target = "P".equals(paymentId) ? payment.id() : paymentId;
        long started = System.nanoTime();

        BillingException ex = assertThrows(BillingException.class,
                () -> fx.refunds.refund(new CreateRefundCommand(target, key, amount)));

        assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofSeconds(1)) < 0);
        assertEquals("VALIDATION", ex.code());
        assertEquals(field, ex.detail());
        assertEquals(0, fx.gateway.refunds.size());
        assertEquals(List.of(), fx.refundRows.all());
    }

    @ParameterizedTest(name = "AC-26: (а) сумма {0} проходит валидацию")
    @ValueSource(strings = {"0.01", " 30 ", "120.5", "1E+1"})
    @Tag("risk-money")
    @DisplayName("AC-26: (а) допустимые суммы")
    void acceptsBoundaryAmounts(String raw) {
        Money amount = ScalarValidator.requireRefundAmount(raw, "amount");
        assertTrue(amount.isPositive());
        assertEquals(2, amount.asBigDecimal().scale());
        assertEquals("999999999999.99",
                ScalarValidator.requireRefundAmount("999999999999.99", "amount").toString());
    }

    @Test
    @DisplayName("AC-26: (б) неизвестный платёж — 404 NOT_FOUND")
    void unknownPaymentIsNotFound() {
        PaymentTestFixture fx = new PaymentTestFixture();

        BillingException ex = assertThrows(BillingException.class,
                () -> fx.refunds.refund(new CreateRefundCommand("pay-unknown", "ref-1", "30.00")));

        assertEquals("NOT_FOUND", ex.code());
        assertEquals("pay-unknown", ex.detail());
        assertEquals(0, fx.gateway.callCount());
    }

    @Test
    @Tag("risk-state")
    @DisplayName("AC-26: (г) платёж PENDING, FAILED, REFUNDED — 422 PAYMENT_NOT_REFUNDABLE со статусом")
    void nonRefundablePaymentsAreRefused() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice pendingInvoice = fx.openInvoice();
        fx.gateway.scriptCharges(chargeCompleted("ch_2", ChargeReply.Status.PENDING, null));
        Payment pending = fx.payments.pay(new CreatePaymentCommand(pendingInvoice.id(), "pay-1")).payment();
        Invoice failedInvoice = fx.openInvoice();
        fx.gateway.scriptCharges(rejected(422));
        Payment failed = fx.payments.pay(new CreatePaymentCommand(failedInvoice.id(), "pay-1")).payment();
        Payment refunded = paidPayment(fx);
        fx.refunds.refund(new CreateRefundCommand(refunded.id(), "ref-all", "120.50"));
        int refundCalls = fx.gateway.refunds.size();
        int refundRows = fx.refundRows.all().size();

        for (Payment payment : List.of(pending, failed, fx.payments.getById(refunded.id()))) {
            BillingException ex = assertThrows(BillingException.class,
                    () -> fx.refunds.refund(new CreateRefundCommand(payment.id(), "ref-x", "1.00")));
            assertEquals("PAYMENT_NOT_REFUNDABLE", ex.code());
            assertEquals(payment.status().name(), ex.detail());
        }
        assertEquals(refundCalls, fx.gateway.refunds.size());
        assertEquals(refundRows, fx.refundRows.all().size());
    }

    @Test
    @Tag("risk-money")
    @DisplayName("AC-26: (д) сумма сверх остатка amount − refundedAmount − PENDING — 422 REFUND_EXCEEDS_PAYMENT с остатком")
    void refundAboveRemainderIsRefused() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Payment payment = paidPayment(fx);
        fx.refunds.refund(new CreateRefundCommand(payment.id(), "ref-1", "30.00"));
        fx.gateway.alwaysRefund(unavailable());
        Refund pending = fx.refunds.refund(new CreateRefundCommand(payment.id(), "ref-2", "50.00")).refund();
        assertEquals(RefundStatus.PENDING, pending.status());
        int calls = fx.gateway.refunds.size();

        BillingException ex = assertThrows(BillingException.class,
                () -> fx.refunds.refund(new CreateRefundCommand(payment.id(), "ref-3", "40.51")));

        assertEquals("REFUND_EXCEEDS_PAYMENT", ex.code());
        assertEquals("40.50", ex.detail());
        assertEquals(calls, fx.gateway.refunds.size());
        assertEquals(2, fx.refundRows.all().size());

        fx.gateway.alwaysRefund(refundCompleted("re_9", RefundReply.Status.SUCCEEDED));
        Refund exact = fx.refunds.refund(new CreateRefundCommand(payment.id(), "ref-3", "40.50")).refund();
        assertEquals(RefundStatus.SUCCEEDED, exact.status());
    }

    @Test
    @Tag("risk-race")
    @DisplayName("AC-37: шаг итога возврата нашёл запись закрытой — платёж, outbox и аудит не меняются, ответ 201 с текущим состоянием")
    void refundTransitionLosesToConcurrentClose() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Payment payment = paidPayment(fx);
        fx.gateway.onRefund(request -> {
            Refund current = fx.refundRows.findById(request.refundId()).orElseThrow();
            fx.refundRows.simulateClosedConcurrently(
                    PaymentPolicy.refundFailed(current, null, PaymentPolicy.NOT_REFUNDED, T0));
        });
        int outboxBefore = fx.outboxRows.all().size();

        ResponseEntity<RefundView> response = new RefundController(fx.refunds)
                .refund(payment.id(), new com.example.billing.adapter.web.PaymentApiViews.RefundRequest("ref-1", "30.00"));

        assertEquals(HttpStatus.CREATED, response.getStatusCode());
        assertEquals("FAILED", response.getBody().status());
        assertEquals("NOT_REFUNDED", response.getBody().failureReason());
        assertUnchanged(fx, payment);
        assertEquals(outboxBefore, fx.outboxRows.all().size());
        assertEquals(List.of("PAYMENT_SUCCEEDED"), fx.auditTypes("PAYMENT", payment.id()));
    }

    private static Payment paidPayment(PaymentTestFixture fx) {
        Invoice invoice = fx.openInvoice();
        Payment payment = fx.payments.pay(new CreatePaymentCommand(invoice.id(), "pay-1")).payment();
        assertEquals(PaymentStatus.SUCCEEDED, payment.status());
        return payment;
    }

    private static void assertUnchanged(PaymentTestFixture fx, Payment payment) {
        Payment current = fx.payments.getById(payment.id());
        assertEquals(PaymentStatus.SUCCEEDED, current.status());
        assertEquals("0.00", current.refundedAmount().toString());
        assertTrue(fx.outboxRows.byAggregate(payment.id()).isEmpty());
    }
}
