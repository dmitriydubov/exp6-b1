package com.example.billing.application;

/**
 * Counters of one reconciliation run over stuck payments and refunds.
 */
public record ReconciliationResult(
        int checked,
        int succeeded,
        int failed,
        int stillPending
) {
}
