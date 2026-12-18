package com.example.billing.application;

import java.time.Duration;

/**
 * Webhook signature key and the allowed distance between the signature timestamp and the service clock.
 */
public record WebhookSettings(
        String secret,
        Duration signatureTolerance
) {

    @Override
    public String toString() {
        return "WebhookSettings[secret=<redacted>, signatureTolerance=" + signatureTolerance + "]";
    }
}
