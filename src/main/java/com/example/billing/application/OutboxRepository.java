package com.example.billing.application;

import com.example.billing.domain.OutboxEvent;
import java.time.Instant;
import java.util.List;

public interface OutboxRepository {

    void append(OutboxEvent event);

    /**
     * Up to {@code limit} unpublished events in write order.
     */
    List<OutboxEvent> findUnpublished(int limit);

    /**
     * Marks an unpublished event as published; returns {@code false} when it was already published.
     */
    boolean markPublished(String id, Instant publishedAt);
}
