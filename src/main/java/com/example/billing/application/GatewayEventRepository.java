package com.example.billing.application;

import com.example.billing.domain.GatewayEvent;

public interface GatewayEventRepository {

    /**
     * Stores an accepted webhook event; returns {@code false} when an event with the same id is already stored.
     */
    boolean insertIfAbsent(GatewayEvent event);
}
