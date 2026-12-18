package com.example.billing.application;

import com.example.billing.domain.OutboxEvent;

/**
 * Publishes unpublished outbox events in write order, outside of any database transaction.
 *
 * <p>A publisher failure stops the batch on that event; the next run starts from it. Delivery is at least once.
 */
public class OutboxRelay {

    public static final int BATCH_LIMIT = 100;

    private final OutboxService outbox;
    private final EventPublisher publisher;

    public OutboxRelay(OutboxService outbox, EventPublisher publisher) {
        this.outbox = outbox;
        this.publisher = publisher;
    }

    public OutboxPublishResult publishPending() {
        int published = 0;
        for (OutboxEvent event : outbox.unpublished(BATCH_LIMIT)) {
            try {
                publisher.publish(event);
            } catch (RuntimeException ex) {
                return new OutboxPublishResult(published, event.id(), ex);
            }
            outbox.markPublished(event.id());
            published++;
        }
        return new OutboxPublishResult(published, null, null);
    }
}
