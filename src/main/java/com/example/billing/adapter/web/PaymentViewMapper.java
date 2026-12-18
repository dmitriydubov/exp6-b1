package com.example.billing.adapter.web;

import com.example.billing.adapter.web.PaymentApiViews.PaymentView;
import com.example.billing.adapter.web.PaymentApiViews.ReconciliationView;
import com.example.billing.adapter.web.PaymentApiViews.RefundView;
import com.example.billing.application.ReconciliationResult;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentStatus;
import com.example.billing.domain.Refund;
import com.example.billing.domain.RefundStatus;
import java.time.Instant;
import org.springframework.http.HttpStatus;

/**
 * Maps payments, refunds, and reconciliation counters to HTTP views and response codes.
 */
public final class PaymentViewMapper {

    private PaymentViewMapper() {
    }

    public static PaymentView toPaymentView(Payment payment, boolean replayed) {
        return new PaymentView(
                payment.id(),
                payment.invoiceId(),
                payment.accountId(),
                payment.amount().toString(),
                payment.refundedAmount().toString(),
                payment.status().name(),
                payment.chargeId(),
                payment.failureReason(),
                payment.attempts(),
                text(payment.createdAt()),
                text(payment.updatedAt()),
                replayed
        );
    }

    public static RefundView toRefundView(Refund refund, boolean replayed) {
        return new RefundView(
                refund.id(),
                refund.paymentId(),
                refund.amount().toString(),
                refund.status().name(),
                refund.gatewayRefundId(),
                refund.failureReason(),
                text(refund.createdAt()),
                text(refund.updatedAt()),
                replayed
        );
    }

    public static ReconciliationView toReconciliationView(ReconciliationResult result) {
        return new ReconciliationView(result.checked(), result.succeeded(), result.failed(), result.stillPending());
    }

    /**
     * {@code 200} for a replay, {@code 202} while the outcome is unknown, {@code 201} otherwise.
     */
    public static HttpStatus writeStatus(PaymentStatus status, boolean replayed) {
        if (replayed) {
            return HttpStatus.OK;
        }
        return status == PaymentStatus.PENDING ? HttpStatus.ACCEPTED : HttpStatus.CREATED;
    }

    public static HttpStatus writeStatus(RefundStatus status, boolean replayed) {
        if (replayed) {
            return HttpStatus.OK;
        }
        return status == RefundStatus.PENDING ? HttpStatus.ACCEPTED : HttpStatus.CREATED;
    }

    private static String text(Instant instant) {
        return instant == null ? null : instant.toString();
    }
}
