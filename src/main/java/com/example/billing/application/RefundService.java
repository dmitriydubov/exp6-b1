package com.example.billing.application;

import com.example.billing.domain.Money;
import com.example.billing.domain.Payment;
import com.example.billing.domain.Refund;
import java.util.List;

/**
 * Partially refunds successful payments through the external gateway: records a {@code PENDING} refund, calls the
 * gateway with retries outside of any database transaction, then records the outcome. Opens no transaction itself.
 */
public class RefundService {

    private final RefundRecorder recorder;
    private final PaymentService payments;
    private final RefundRepository refunds;
    private final PaymentGateway gateway;
    private final GatewayRetrier retrier;

    public RefundService(
            RefundRecorder recorder,
            PaymentService payments,
            RefundRepository refunds,
            PaymentGateway gateway,
            GatewayRetrier retrier
    ) {
        this.recorder = recorder;
        this.payments = payments;
        this.refunds = refunds;
        this.gateway = gateway;
        this.retrier = retrier;
    }

    public RefundWriteResult refund(CreateRefundCommand cmd) {
        String paymentId = InputValidator.requireKey(cmd.paymentId(), "paymentId");
        String key = InputValidator.requireKey(cmd.idempotencyKey(), "idempotencyKey");
        Money amount = ScalarValidator.requireRefundAmount(cmd.amount(), "amount");
        RefundWriteResult started = recorder.start(paymentId, key, amount);
        if (started.replayed()) {
            return started;
        }
        Refund pending = started.refund();
        Payment payment = payments.getById(paymentId);
        RefundRequest request = new RefundRequest(pending.id(), payment.chargeId(), pending.amount());
        GatewayRetrier.Attempted<RefundReply> attempted = retrier.call(() -> gateway.refund(request));
        RefundTransition recorded = recorder.recordRefund(pending, GatewayOutcomes.ofRefund(attempted.result()));
        return new RefundWriteResult(recorded.refund(), false);
    }

    public List<Refund> listByPayment(String rawPaymentId) {
        Payment payment = payments.getById(rawPaymentId);
        return refunds.findByPayment(payment.id());
    }
}
