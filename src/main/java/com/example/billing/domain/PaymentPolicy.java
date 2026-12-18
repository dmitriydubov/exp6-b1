package com.example.billing.domain;

import java.time.Instant;

/**
 * Pure rules for gateway payments and refunds: creation, terminal transitions, refund limits, and failure reasons.
 */
public final class PaymentPolicy {

    private static final String DECLINED_PREFIX = "DECLINED:";
    private static final String REJECTED_PREFIX = "GATEWAY_REJECTED:";

    public static final String NOT_CHARGED = "NOT_CHARGED";
    public static final String NOT_REFUNDED = "NOT_REFUNDED";
    public static final String REFUND_FAILED = "FAILED";

    private PaymentPolicy() {
    }

    public static Payment newPending(String id, Invoice invoice, String idempotencyKey, Instant now) {
        return new Payment(
                id,
                invoice.id(),
                invoice.accountId(),
                idempotencyKey,
                invoice.total(),
                Money.ZERO,
                PaymentStatus.PENDING,
                null,
                null,
                0,
                now,
                now
        );
    }

    /**
     * Keeps the payment {@code PENDING}, remembering the charge id (when known) and the number of charge calls.
     */
    public static Payment stillPending(Payment current, String chargeId, Integer attempts, Instant now) {
        return withOutcome(current, PaymentStatus.PENDING, chargeId, null, attempts, now);
    }

    public static Payment succeeded(Payment current, String chargeId, Integer attempts, Instant now) {
        return withOutcome(current, PaymentStatus.SUCCEEDED, chargeId, null, attempts, now);
    }

    public static Payment failed(Payment current, String chargeId, String reason, Integer attempts, Instant now) {
        return withOutcome(current, PaymentStatus.FAILED, chargeId, reason, attempts, now);
    }

    public static boolean isRefundable(Payment payment) {
        return payment.status() == PaymentStatus.SUCCEEDED || payment.status() == PaymentStatus.PARTIALLY_REFUNDED;
    }

    /**
     * Amount still available for new refunds: {@code amount − refundedAmount − pendingRefunds}.
     */
    public static Money refundableRemainder(Payment payment, Money pendingRefunds) {
        return payment.amount().subtract(payment.refundedAmount()).subtract(pendingRefunds);
    }

    public static Payment withSucceededRefund(Payment current, Money refundAmount, Instant now) {
        Money refunded = current.refundedAmount().add(refundAmount);
        PaymentStatus status = refunded.compareTo(current.amount()) >= 0
                ? PaymentStatus.REFUNDED
                : PaymentStatus.PARTIALLY_REFUNDED;
        return new Payment(
                current.id(),
                current.invoiceId(),
                current.accountId(),
                current.idempotencyKey(),
                current.amount(),
                refunded,
                status,
                current.chargeId(),
                current.failureReason(),
                current.attempts(),
                current.createdAt(),
                now
        );
    }

    public static Refund newPendingRefund(String id, Payment payment, String idempotencyKey, Money amount, Instant now) {
        return new Refund(id, payment.id(), idempotencyKey, amount, RefundStatus.PENDING, null, null, now, now);
    }

    public static Refund refundSucceeded(Refund current, String gatewayRefundId, Instant now) {
        return withRefundOutcome(current, RefundStatus.SUCCEEDED, gatewayRefundId, null, now);
    }

    public static Refund refundFailed(Refund current, String gatewayRefundId, String reason, Instant now) {
        return withRefundOutcome(current, RefundStatus.FAILED, gatewayRefundId, reason, now);
    }

    public static String declineReason(String declineCode) {
        return DECLINED_PREFIX + (declineCode == null ? "" : declineCode);
    }

    public static String rejectionReason(int httpStatus) {
        return REJECTED_PREFIX + httpStatus;
    }

    private static Payment withOutcome(
            Payment current,
            PaymentStatus status,
            String chargeId,
            String reason,
            Integer attempts,
            Instant now
    ) {
        return new Payment(
                current.id(),
                current.invoiceId(),
                current.accountId(),
                current.idempotencyKey(),
                current.amount(),
                current.refundedAmount(),
                status,
                chargeId == null ? current.chargeId() : chargeId,
                reason,
                attempts == null ? current.attempts() : attempts,
                current.createdAt(),
                now
        );
    }

    private static Refund withRefundOutcome(
            Refund current,
            RefundStatus status,
            String gatewayRefundId,
            String reason,
            Instant now
    ) {
        return new Refund(
                current.id(),
                current.paymentId(),
                current.idempotencyKey(),
                current.amount(),
                status,
                gatewayRefundId == null ? current.gatewayRefundId() : gatewayRefundId,
                reason,
                current.createdAt(),
                now
        );
    }
}
