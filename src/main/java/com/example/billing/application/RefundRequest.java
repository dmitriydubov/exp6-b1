package com.example.billing.application;

import com.example.billing.domain.Money;

/**
 * Refund of a charge: {@code refundId} is both the merchant reference and the gateway idempotency key.
 */
public record RefundRequest(
        String refundId,
        String chargeId,
        Money amount
) {
}
