package com.example.billing.domain;

import java.time.Instant;

/**
 * Webhook notification of the payment gateway accepted after signature and body validation.
 */
public record GatewayEvent(
        String eventId,
        GatewayEventType type,
        String chargeId,
        String merchantReference,
        Instant occurredAt,
        String declineCode,
        Instant receivedAt
) {
}
