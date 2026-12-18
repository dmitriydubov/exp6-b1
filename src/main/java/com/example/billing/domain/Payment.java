package com.example.billing.domain;

import java.time.Instant;

/**
 * Charge of the full invoice total through the external payment gateway.
 *
 * <p>{@code attempts} counts charge calls made to the gateway; {@code refundedAmount} is the sum of successful refunds.
 */
public record Payment(
        String id,
        String invoiceId,
        String accountId,
        String idempotencyKey,
        Money amount,
        Money refundedAmount,
        PaymentStatus status,
        String chargeId,
        String failureReason,
        int attempts,
        Instant createdAt,
        Instant updatedAt
) {
}
