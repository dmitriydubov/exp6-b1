package com.example.billing.application;

import com.example.billing.domain.Money;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentPolicy;
import com.example.billing.domain.Refund;
import com.example.billing.domain.RefundStatus;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.transaction.annotation.Transactional;

/**
 * Short database transactions of the refund flow; the gateway is never called from here.
 *
 * <p>Both steps first lock the payment row, so concurrent refunds see each other's {@code PENDING} amounts and the sum
 * of successful and pending refunds never exceeds the payment amount.
 */
public class RefundRecorder {

    private static final String ENTITY_PAYMENT = "PAYMENT";

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final OutboxService outbox;
    private final AuditService audit;
    private final IdGenerator ids;
    private final Clock clock;

    public RefundRecorder(
            PaymentRepository payments,
            RefundRepository refunds,
            OutboxService outbox,
            AuditService audit,
            IdGenerator ids,
            Clock clock
    ) {
        this.payments = payments;
        this.refunds = refunds;
        this.outbox = outbox;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
    }

    /**
     * Records a new {@code PENDING} refund or returns the refund already created with this key. Order of refusals:
     * unknown payment, replay with another amount, payment not refundable, amount above the remainder.
     */
    @Transactional
    public RefundWriteResult start(String paymentId, String idempotencyKey, Money amount) {
        Payment payment = payments.findByIdForUpdate(paymentId).orElseThrow(() -> BillingException.notFound(paymentId));
        Optional<Refund> existing = refunds.findByPaymentAndKey(paymentId, idempotencyKey);
        if (existing.isPresent()) {
            return verifyReplay(existing.get(), amount);
        }
        if (!PaymentPolicy.isRefundable(payment)) {
            throw BillingException.unprocessable("PAYMENT_NOT_REFUNDABLE", payment.status().name());
        }
        Money remainder = PaymentPolicy.refundableRemainder(payment, refunds.sumPendingAmount(paymentId));
        if (amount.compareTo(remainder) > 0) {
            throw BillingException.unprocessable("REFUND_EXCEEDS_PAYMENT", remainder.toString());
        }
        Refund created = PaymentPolicy.newPendingRefund(ids.nextId(), payment, idempotencyKey, amount, clock.instant());
        if (!refunds.insertIfAbsent(created)) {
            Refund raced = refunds.findByPaymentAndKey(paymentId, idempotencyKey)
                    .orElseThrow(() -> BillingException.conflict("IDEMPOTENCY_CONFLICT", idempotencyKey));
            return verifyReplay(raced, amount);
        }
        return new RefundWriteResult(created, false);
    }

    /**
     * Records the outcome of refund calls or of a status query.
     */
    @Transactional
    public RefundTransition recordRefund(Refund refund, RefundOutcome outcome) {
        Payment payment = payments.findByIdForUpdate(refund.paymentId())
                .orElseThrow(() -> BillingException.notFound(refund.paymentId()));
        Refund current = reload(refund.id());
        if (current.status() != RefundStatus.PENDING) {
            return new RefundTransition(current, false);
        }
        Instant now = clock.instant();
        return switch (outcome) {
            case RefundOutcome.Succeeded succeeded -> succeed(payment, current, succeeded, now);
            case RefundOutcome.Failed failed -> fail(current, failed, now);
            case RefundOutcome.Unchanged ignored -> new RefundTransition(current, false);
        };
    }

    private RefundTransition succeed(Payment payment, Refund current, RefundOutcome.Succeeded outcome, Instant now) {
        Refund updated = PaymentPolicy.refundSucceeded(current, outcome.gatewayRefundId(), now);
        if (!refunds.updateIfPending(updated)) {
            return new RefundTransition(reload(current.id()), false);
        }
        Payment refunded = PaymentPolicy.withSucceededRefund(payment, updated.amount(), now);
        if (!payments.updateRefundTotals(refunded)) {
            throw new IllegalStateException("payment " + payment.id() + " is not refundable");
        }
        outbox.paymentRefunded(refunded, updated);
        audit.append(ENTITY_PAYMENT, refunded.id(), "PAYMENT_REFUNDED", "refundId=" + updated.id()
                + ",amount=" + updated.amount() + ",refundedTotal=" + refunded.refundedAmount());
        return new RefundTransition(updated, true);
    }

    private RefundTransition fail(Refund current, RefundOutcome.Failed outcome, Instant now) {
        Refund updated = PaymentPolicy.refundFailed(current, outcome.gatewayRefundId(), outcome.reason(), now);
        if (!refunds.updateIfPending(updated)) {
            return new RefundTransition(reload(current.id()), false);
        }
        return new RefundTransition(updated, true);
    }

    private Refund reload(String refundId) {
        return refunds.findById(refundId).orElseThrow(() -> BillingException.notFound(refundId));
    }

    private static RefundWriteResult verifyReplay(Refund existing, Money amount) {
        if (!existing.amount().equals(amount)) {
            throw BillingException.conflict("IDEMPOTENCY_CONFLICT", existing.idempotencyKey());
        }
        return new RefundWriteResult(existing, true);
    }
}
