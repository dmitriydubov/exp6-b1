package com.example.billing.adapter.outbox;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.domain.OutboxEvent;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class LoggingEventPublisherTest {

    @Test
    @DisplayName("AC-30: адаптер публикации пишет строку лога с id, seq, eventType, агрегатом и payload")
    void logsPublishedEvent(CapturedOutput output) {
        OutboxEvent event = new OutboxEvent("evt-id-42", 7L, "PAYMENT", "pay-9", "PAYMENT_FAILED",
                "{\"paymentId\":\"pay-9\",\"invoiceId\":\"inv-3\",\"reason\":\"NOT_CHARGED\"}",
                Instant.parse("2027-03-10T12:00:00Z"), null);

        new LoggingEventPublisher().publish(event);

        String line = output.getAll().lines().filter(l -> l.contains("evt-id-42")).findFirst().orElseThrow();
        assertTrue(line.contains("eventType=PAYMENT_FAILED"), line);
        assertTrue(line.contains("seq=7"), line);
        assertTrue(line.contains("aggregateType=PAYMENT"), line);
        assertTrue(line.contains("aggregateId=pay-9"), line);
        assertTrue(line.contains("NOT_CHARGED"), line);
    }
}
