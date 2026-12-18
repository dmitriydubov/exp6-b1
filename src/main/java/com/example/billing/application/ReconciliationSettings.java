package com.example.billing.application;

import java.time.Duration;

/**
 * Age after which a {@code PENDING} payment or refund is checked against the gateway.
 */
public record ReconciliationSettings(
        Duration stuckAfter
) {
}
