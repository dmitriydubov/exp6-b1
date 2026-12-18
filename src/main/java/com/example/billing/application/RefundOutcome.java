package com.example.billing.application;

/**
 * What a step should record for a {@code PENDING} refund.
 */
public sealed interface RefundOutcome {

    record Succeeded(String gatewayRefundId) implements RefundOutcome {
    }

    record Failed(String gatewayRefundId, String reason) implements RefundOutcome {
    }

    /**
     * Outcome still unknown: the refund stays {@code PENDING}.
     */
    record Unchanged() implements RefundOutcome {
    }
}
