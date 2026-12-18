package com.example.billing.application;

import static com.example.billing.application.FakePaymentGateway.chargeCompleted;
import static com.example.billing.application.FakePaymentGateway.rejected;
import static com.example.billing.application.FakePaymentGateway.unavailable;
import static com.example.billing.application.PaymentTestFixture.T0;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.example.billing.domain.Invoice;
import com.example.billing.domain.InvoiceStatus;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentStatus;
import com.example.billing.domain.Refund;
import com.example.billing.domain.RefundStatus;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

class ReconciliationServiceTest {

    private static final Instant BEFORE_THRESHOLD = Instant.parse("2027-03-10T12:14:59Z");
    private static final Instant THRESHOLD = Instant.parse("2027-03-10T12:15:00Z");

    @Test
    @Tag("risk-time")
    @DisplayName("AC-20: сверка платежей — граница stuck-after, итоги SUCCEEDED, DECLINED, PENDING, 404 и временная ошибка")
    void reconcilesStuckPayments() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Payment stuck = exhaustedPayment(fx);
        Invoice settled = fx.openInvoice();
        fx.gateway.alwaysCharge(chargeCompleted("ch_1", ChargeReply.Status.SUCCEEDED, null));
        fx.payments.pay(new CreatePaymentCommand(settled.id(), "pay-ok"));
        Invoice declined = fx.openInvoice();
        fx.gateway.alwaysCharge(rejected(422));
        fx.payments.pay(new CreatePaymentCommand(declined.id(), "pay-no"));

        fx.base.setNow(BEFORE_THRESHOLD);
        assertEquals(new ReconciliationResult(0, 0, 0, 0), fx.reconciliation.reconcile());
        assertEquals(List.of(), fx.gateway.chargeLookups);

        fx.base.setNow(THRESHOLD);
        fx.gateway.chargeLookup(new GatewayLookup.Found<>(new ChargeReply("ch_7", ChargeReply.Status.PENDING, null)));
        assertEquals(new ReconciliationResult(1, 0, 0, 1), fx.reconciliation.reconcile());
        fx.gateway.chargeLookup(new GatewayLookup.Unavailable<>("HTTP 503"));
        assertEquals(new ReconciliationResult(1, 0, 0, 1), fx.reconciliation.reconcile());
        assertEquals(List.of(stuck.id(), stuck.id()), fx.gateway.chargeLookups);
        assertEquals(stuck, fx.payments.getById(stuck.id()));

        fx.gateway.chargeLookup(new GatewayLookup.Found<>(new ChargeReply("ch_7", ChargeReply.Status.SUCCEEDED, null)));
        assertEquals(new ReconciliationResult(1, 1, 0, 0), fx.reconciliation.reconcile());
        Payment succeeded = fx.payments.getById(stuck.id());
        assertEquals(PaymentStatus.SUCCEEDED, succeeded.status());
        assertEquals("ch_7", succeeded.chargeId());
        assertEquals(3, succeeded.attempts());
        assertEquals(THRESHOLD, succeeded.updatedAt());
        Invoice paid = fx.invoice(stuck.invoiceId());
        assertEquals(InvoiceStatus.PAID, paid.status());
        assertEquals(THRESHOLD, paid.paidAt());
        assertEquals("INVOICE_PAID", fx.outboxRows.byAggregate(paid.id()).get(0).eventType());
        assertEquals(List.of("PAYMENT_SUCCEEDED"), fx.auditTypes("PAYMENT", stuck.id()));
        assertEquals(new ReconciliationResult(0, 0, 0, 0), fx.reconciliation.reconcile());

        PaymentTestFixture declinedFx = withStuckPayment(new GatewayLookup.Found<>(
                new ChargeReply("ch_8", ChargeReply.Status.DECLINED, "do_not_honor")));
        assertEquals(new ReconciliationResult(1, 0, 1, 0), declinedFx.reconciliation.reconcile());
        Payment declinedPayment = declinedFx.paymentRows.all().get(0);
        assertEquals("DECLINED:do_not_honor", declinedPayment.failureReason());
        assertEquals("ch_8", declinedPayment.chargeId());
        assertEquals("PAYMENT_FAILED", declinedFx.outboxRows.all().get(0).eventType());

        PaymentTestFixture notCharged = withStuckPayment(new GatewayLookup.NotFound<>());
        assertEquals(new ReconciliationResult(1, 0, 1, 0), notCharged.reconciliation.reconcile());
        Payment missing = notCharged.paymentRows.all().get(0);
        assertEquals(PaymentStatus.FAILED, missing.status());
        assertEquals("NOT_CHARGED", missing.failureReason());
        assertEquals("PAYMENT_FAILED", notCharged.outboxRows.all().get(0).eventType());
        assertEquals(InvoiceStatus.OPEN, notCharged.invoice(missing.invoiceId()).status());
    }

    @Test
    @Tag("risk-time")
    @DisplayName("AC-21: сверка возвратов — SUCCEEDED, FAILED, 404, временная ошибка; счётчики суммируют платежи и возвраты")
    void reconcilesStuckRefunds() {
        RefundCase succeeded = refundCase(new GatewayLookup.Found<>(new RefundReply("re_7", RefundReply.Status.SUCCEEDED)));
        assertEquals(new ReconciliationResult(2, 1, 0, 1), succeeded.fx.reconciliation.reconcile());
        Refund closed = succeeded.fx.refundRows.findById(succeeded.refund.id()).orElseThrow();
        assertEquals(RefundStatus.SUCCEEDED, closed.status());
        assertEquals("re_7", closed.gatewayRefundId());
        Payment refunded = succeeded.fx.payments.getById(succeeded.payment.id());
        assertEquals("30.00", refunded.refundedAmount().toString());
        assertEquals(PaymentStatus.PARTIALLY_REFUNDED, refunded.status());
        assertEquals("PAYMENT_REFUNDED", succeeded.fx.outboxRows.byAggregate(refunded.id()).get(0).eventType());
        assertEquals(List.of(succeeded.pendingPayment.id()), succeeded.fx.gateway.chargeLookups);

        RefundCase failed = refundCase(new GatewayLookup.Found<>(new RefundReply("re_8", RefundReply.Status.FAILED)));
        assertEquals(new ReconciliationResult(2, 0, 1, 1), failed.fx.reconciliation.reconcile());
        Refund failedRefund = failed.fx.refundRows.findById(failed.refund.id()).orElseThrow();
        assertEquals("FAILED", failedRefund.failureReason());
        assertEquals("re_8", failedRefund.gatewayRefundId());
        assertEquals("0.00", failed.fx.payments.getById(failed.payment.id()).refundedAmount().toString());

        RefundCase missing = refundCase(new GatewayLookup.NotFound<>());
        assertEquals(new ReconciliationResult(2, 0, 1, 1), missing.fx.reconciliation.reconcile());
        Refund notRefunded = missing.fx.refundRows.findById(missing.refund.id()).orElseThrow();
        assertEquals(RefundStatus.FAILED, notRefunded.status());
        assertEquals("NOT_REFUNDED", notRefunded.failureReason());
        assertNull(notRefunded.gatewayRefundId());

        RefundCase down = refundCase(new GatewayLookup.Unavailable<>("HTTP 503"));
        assertEquals(new ReconciliationResult(2, 0, 0, 2), down.fx.reconciliation.reconcile());
        assertEquals(down.refund, down.fx.refundRows.findById(down.refund.id()).orElseThrow());
        assertEquals(PaymentStatus.SUCCEEDED, down.fx.payments.getById(down.payment.id()).status());
    }

    private record RefundCase(PaymentTestFixture fx, Payment payment, Refund refund, Payment pendingPayment) {
    }

    private static RefundCase refundCase(GatewayLookup<RefundReply> refundLookup) {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.openInvoice();
        Payment payment = fx.payments.pay(new CreatePaymentCommand(invoice.id(), "pay-1")).payment();
        fx.gateway.alwaysRefund(unavailable());
        Refund refund = fx.refunds.refund(new CreateRefundCommand(payment.id(), "ref-1", "30.00")).refund();
        assertEquals(RefundStatus.PENDING, refund.status());
        Payment pendingPayment = exhaustedPayment(fx);
        fx.base.setNow(THRESHOLD);
        fx.gateway.refundLookup(refundLookup);
        fx.gateway.chargeLookup(new GatewayLookup.Found<>(new ChargeReply("ch_5", ChargeReply.Status.PENDING, null)));
        return new RefundCase(fx, payment, refund, pendingPayment);
    }

    private static PaymentTestFixture withStuckPayment(GatewayLookup<ChargeReply> lookup) {
        PaymentTestFixture fx = new PaymentTestFixture();
        exhaustedPayment(fx);
        fx.base.setNow(THRESHOLD);
        fx.gateway.chargeLookup(lookup);
        return fx;
    }

    private static Payment exhaustedPayment(PaymentTestFixture fx) {
        Invoice invoice = fx.openInvoice();
        fx.gateway.alwaysCharge(unavailable());
        Payment payment = fx.payments.pay(new CreatePaymentCommand(invoice.id(), "pay-stuck")).payment();
        assertEquals(PaymentStatus.PENDING, payment.status());
        assertEquals(T0, payment.createdAt());
        return payment;
    }
}
