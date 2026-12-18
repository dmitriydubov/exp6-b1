package com.example.billing.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code billing.outbox.*}: background publication of outbox events.
 */
@ConfigurationProperties("billing.outbox")
public record OutboxProperties(
        Duration publishInterval
) {
}
