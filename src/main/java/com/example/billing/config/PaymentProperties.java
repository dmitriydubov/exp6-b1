package com.example.billing.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code billing.payments.*}: reconciliation of stuck payments and refunds.
 */
@ConfigurationProperties("billing.payments")
public record PaymentProperties(
        Duration stuckAfter,
        Duration reconcileInterval
) {
}
