package com.example.billing.adapter.outbox;

import com.example.billing.application.EventPublisher;
import com.example.billing.domain.OutboxEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Publication port that writes each outbox event to the log; payloads carry only identifiers, codes, and amounts.
 */
public class LoggingEventPublisher implements EventPublisher {

    private static final Logger LOG = LoggerFactory.getLogger(LoggingEventPublisher.class);

    @Override
    public void publish(OutboxEvent event) {
        LOG.info("Outbox event published: id={}, seq={}, eventType={}, aggregateType={}, aggregateId={}, payload={}",
                event.id(), event.seq(), event.eventType(), event.aggregateType(), event.aggregateId(),
                event.payload());
    }
}
