package com.example.billing.domain;

import java.time.Instant;

/**
 * Partial or full refund of a successful payment through the external payment gateway.
 */
public record Refund(
        String id,
        String paymentId,
        String idempotencyKey,
        Money amount,
        RefundStatus status,
        String gatewayRefundId,
        String failureReason,
        Instant createdAt,
        Instant updatedAt
) {
}
