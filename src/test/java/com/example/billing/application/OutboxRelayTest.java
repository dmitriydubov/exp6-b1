package com.example.billing.application;

import static com.example.billing.application.PaymentTestFixture.T0;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.domain.Invoice;
import com.example.billing.domain.OutboxEvent;
import com.example.billing.domain.Payment;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

class OutboxRelayTest {

    @Test
    @Tag("risk-order")
    @DisplayName("AC-30: публикация в порядке seq, published_at из часов, сбой порта останавливает партию, повтор с упавшего")
    void publishesInSeqOrderAndResumesAfterFailure() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.openInvoice();
        Payment payment = fx.payments.pay(new CreatePaymentCommand(invoice.id(), "pay-1")).payment();
        fx.outbox.paymentFailed(payment);
        fx.outbox.paymentFailed(payment);
        List<OutboxEvent> written = fx.outboxRows.all();
        assertEquals(3, written.size());
        assertEquals(List.of(1L, 2L, 3L), written.stream().map(OutboxEvent::seq).toList());

        List<String> delivered = new ArrayList<>();
        boolean[] failSecond = {true};
        OutboxRelay relay = new OutboxRelay(fx.outbox, event -> {
            if (failSecond[0] && event.seq() == 2L) {
                throw new IllegalStateException("broker down");
            }
            delivered.add(event.id());
        });
        Instant firstRun = T0.plusSeconds(5);
        fx.base.setNow(firstRun);

        OutboxPublishResult stopped = relay.publishPending();

        assertEquals(1, stopped.published());
        assertTrue(stopped.stopped());
        assertEquals(written.get(1).id(), stopped.failedEventId());
        assertEquals(List.of(written.get(0).id()), delivered);
        assertEquals(firstRun, fx.outboxRows.all().get(0).publishedAt());
        assertNull(fx.outboxRows.all().get(1).publishedAt());
        assertNull(fx.outboxRows.all().get(2).publishedAt());

        failSecond[0] = false;
        Instant secondRun = T0.plusSeconds(6);
        fx.base.setNow(secondRun);
        OutboxPublishResult resumed = relay.publishPending();

        assertEquals(2, resumed.published());
        assertEquals(written.stream().map(OutboxEvent::id).toList(), delivered);
        assertEquals(List.of(firstRun, secondRun, secondRun),
                fx.outboxRows.all().stream().map(OutboxEvent::publishedAt).toList());
        assertEquals(0, relay.publishPending().published());
        assertEquals(3, delivered.size());
    }
}
