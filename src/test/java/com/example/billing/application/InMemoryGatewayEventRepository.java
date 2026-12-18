package com.example.billing.application;

import com.example.billing.domain.GatewayEvent;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * In-memory store of accepted webhook events keyed by event id.
 */
public final class InMemoryGatewayEventRepository implements GatewayEventRepository {

    private final Map<String, GatewayEvent> rows = new LinkedHashMap<>();

    @Override
    public boolean insertIfAbsent(GatewayEvent event) {
        return rows.putIfAbsent(event.eventId(), event) == null;
    }

    public List<GatewayEvent> all() {
        return List.copyOf(rows.values());
    }
}
