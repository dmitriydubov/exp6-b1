package com.example.billing.application;

import com.example.billing.domain.OutboxEvent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * In-memory outbox port that assigns {@code seq} on append.
 */
public final class InMemoryOutboxRepository implements OutboxRepository {

    private final List<OutboxEvent> rows = new ArrayList<>();
    private long nextSeq = 1L;

    @Override
    public void append(OutboxEvent event) {
        rows.add(new OutboxEvent(event.id(), nextSeq++, event.aggregateType(), event.aggregateId(), event.eventType(),
                event.payload(), event.createdAt(), event.publishedAt()));
    }

    @Override
    public List<OutboxEvent> findUnpublished(int limit) {
        return rows.stream().filter(e -> e.publishedAt() == null).limit(limit).toList();
    }

    @Override
    public boolean markPublished(String id, Instant publishedAt) {
        for (int i = 0; i < rows.size(); i++) {
            OutboxEvent e = rows.get(i);
            if (e.id().equals(id) && e.publishedAt() == null) {
                rows.set(i, new OutboxEvent(e.id(), e.seq(), e.aggregateType(), e.aggregateId(), e.eventType(),
                        e.payload(), e.createdAt(), publishedAt));
                return true;
            }
        }
        return false;
    }

    public List<OutboxEvent> all() {
        return List.copyOf(rows);
    }

    public List<OutboxEvent> byAggregate(String aggregateId) {
        return rows.stream().filter(e -> e.aggregateId().equals(aggregateId)).toList();
    }
}
