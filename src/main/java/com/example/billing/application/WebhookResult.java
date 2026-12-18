package com.example.billing.application;

public record WebhookResult(
        String eventId,
        WebhookOutcome outcome
) {
}
