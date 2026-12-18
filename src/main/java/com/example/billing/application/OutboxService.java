package com.example.billing.application;

import com.example.billing.domain.Invoice;
import com.example.billing.domain.OutboxEvent;
import com.example.billing.domain.Payment;
import com.example.billing.domain.Refund;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.transaction.annotation.Transactional;

/**
 * Writes integration events into the outbox within the caller's transaction and marks them published.
 */
public class OutboxService {

    public static final String AGGREGATE_INVOICE = "INVOICE";
    public static final String AGGREGATE_PAYMENT = "PAYMENT";
    public static final String INVOICE_PAID = "INVOICE_PAID";
    public static final String PAYMENT_FAILED = "PAYMENT_FAILED";
    public static final String PAYMENT_REFUNDED = "PAYMENT_REFUNDED";

    private final OutboxRepository events;
    private final IdGenerator ids;
    private final Clock clock;

    public OutboxService(OutboxRepository events, IdGenerator ids, Clock clock) {
        this.events = events;
        this.ids = ids;
        this.clock = clock;
    }

    public void invoicePaid(Invoice invoice, Payment payment, Instant paidAt) {
        append(AGGREGATE_INVOICE, invoice.id(), INVOICE_PAID, JsonPayload.object(
                "invoiceId", invoice.id(),
                "accountId", invoice.accountId(),
                "subscriptionId", invoice.subscriptionId(),
                "paymentId", payment.id(),
                "amount", payment.amount().toString(),
                "paidAt", paidAt.toString()
        ));
    }

    public void paymentFailed(Payment payment) {
        append(AGGREGATE_PAYMENT, payment.id(), PAYMENT_FAILED, JsonPayload.object(
                "paymentId", payment.id(),
                "invoiceId", payment.invoiceId(),
                "reason", payment.failureReason()
        ));
    }

    public void paymentRefunded(Payment payment, Refund refund) {
        append(AGGREGATE_PAYMENT, payment.id(), PAYMENT_REFUNDED, JsonPayload.object(
                "paymentId", payment.id(),
                "refundId", refund.id(),
                "amount", refund.amount().toString(),
                "refundedTotal", payment.refundedAmount().toString()
        ));
    }

    public List<OutboxEvent> unpublished(int limit) {
        return events.findUnpublished(limit);
    }

    @Transactional
    public boolean markPublished(String eventId) {
        return events.markPublished(eventId, clock.instant());
    }

    private void append(String aggregateType, String aggregateId, String eventType, String payload) {
        events.append(new OutboxEvent(ids.nextId(), 0L, aggregateType, aggregateId, eventType, payload, clock.instant(), null));
    }
}
