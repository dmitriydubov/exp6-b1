package com.example.billing.application;

/**
 * Result of one publication batch; {@code failedEventId} names the event the batch stopped on, if any.
 */
public record OutboxPublishResult(
        int published,
        String failedEventId,
        RuntimeException failure
) {

    public boolean stopped() {
        return failedEventId != null;
    }
}
