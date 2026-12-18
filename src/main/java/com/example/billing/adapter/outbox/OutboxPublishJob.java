package com.example.billing.adapter.outbox;

import com.example.billing.application.OutboxPublishResult;
import com.example.billing.application.OutboxRelay;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Publishes pending outbox events every {@code billing.outbox.publish-interval}.
 */
public class OutboxPublishJob {

    private static final Logger LOG = LoggerFactory.getLogger(OutboxPublishJob.class);

    private final OutboxRelay relay;

    public OutboxPublishJob(OutboxRelay relay) {
        this.relay = relay;
    }

    @Scheduled(
            fixedDelayString = "${billing.outbox.publish-interval}",
            initialDelayString = "${billing.outbox.publish-interval}"
    )
    public void run() {
        OutboxPublishResult result = relay.publishPending();
        if (result.stopped()) {
            LOG.warn("Outbox publication stopped at event {}; the next run retries it", result.failedEventId(),
                    result.failure());
        }
    }
}
