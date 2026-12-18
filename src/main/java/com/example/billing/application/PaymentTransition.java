package com.example.billing.application;

import com.example.billing.domain.Payment;

/**
 * Payment state after a step; {@code applied} is {@code true} only when this step moved it out of {@code PENDING}.
 */
public record PaymentTransition(
        Payment payment,
        boolean applied
) {
}
