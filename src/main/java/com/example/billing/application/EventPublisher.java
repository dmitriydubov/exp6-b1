package com.example.billing.application;

import com.example.billing.domain.OutboxEvent;

/**
 * Delivers an outbox event to other services; a thrown exception means the event was not delivered.
 */
public interface EventPublisher {

    void publish(OutboxEvent event);
}
