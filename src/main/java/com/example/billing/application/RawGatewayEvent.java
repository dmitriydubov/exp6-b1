package com.example.billing.application;

import java.util.Set;

/**
 * Webhook body fields as sent: a value is {@code null} when absent or JSON {@code null}; names of fields present with a
 * non-string value are listed in {@code nonTextFields}.
 */
public record RawGatewayEvent(
        String eventId,
        String type,
        String chargeId,
        String merchantReference,
        String occurredAt,
        String declineCode,
        Set<String> nonTextFields
) {

    public RawGatewayEvent {
        nonTextFields = Set.copyOf(nonTextFields);
    }
}
