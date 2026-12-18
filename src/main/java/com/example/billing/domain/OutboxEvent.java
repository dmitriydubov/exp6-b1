package com.example.billing.domain;

import java.time.Instant;

/**
 * Integration event stored in the transactional outbox; {@code seq} is assigned by storage on insert.
 */
public record OutboxEvent(
        String id,
        long seq,
        String aggregateType,
        String aggregateId,
        String eventType,
        String payload,
        Instant createdAt,
        Instant publishedAt
) {
}
