package com.example.billing.application;

import com.example.billing.domain.Money;

/**
 * Charge of a payment: {@code paymentId} is both the merchant reference and the gateway idempotency key.
 */
public record ChargeRequest(
        String paymentId,
        String invoiceId,
        Money amount
) {
}
