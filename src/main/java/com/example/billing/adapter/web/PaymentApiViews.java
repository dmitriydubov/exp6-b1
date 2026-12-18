package com.example.billing.adapter.web;

/**
 * HTTP request and response payload records of payments, refunds, reconciliation, and the gateway webhook.
 */
public final class PaymentApiViews {

    private PaymentApiViews() {
    }

    public record PaymentRequest(String idempotencyKey) {
    }

    public record PaymentView(
            String id,
            String invoiceId,
            String accountId,
            String amount,
            String refundedAmount,
            String status,
            String chargeId,
            String failureReason,
            int attempts,
            String createdAt,
            String updatedAt,
            boolean replayed
    ) {
    }

    public record RefundRequest(String idempotencyKey, String amount) {
    }

    public record RefundView(
            String id,
            String paymentId,
            String amount,
            String status,
            String gatewayRefundId,
            String failureReason,
            String createdAt,
            String updatedAt,
            boolean replayed
    ) {
    }

    public record ReconciliationView(
            int checked,
            int succeeded,
            int failed,
            int stillPending
    ) {
    }

    public record WebhookAckView(String eventId, String outcome) {
    }
}
