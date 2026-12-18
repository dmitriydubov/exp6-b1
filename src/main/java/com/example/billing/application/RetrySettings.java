package com.example.billing.application;

import java.time.Duration;

/**
 * Gateway call budget per operation: at most {@code maxAttempts} calls, the pause before call {@code n + 1} is
 * {@code initialBackoff × 2^(n − 1)}.
 */
public record RetrySettings(
        int maxAttempts,
        Duration initialBackoff
) {
}
