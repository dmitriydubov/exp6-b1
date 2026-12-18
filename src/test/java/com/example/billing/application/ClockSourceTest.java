package com.example.billing.application;

import static com.example.billing.application.FakePaymentGateway.unavailable;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.example.billing.domain.AuditEvent;
import com.example.billing.domain.Invoice;
import com.example.billing.domain.OutboxEvent;
import com.example.billing.domain.Payment;
import com.example.billing.domain.Refund;
import com.example.billing.testsupport.SourceFiles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

class ClockSourceTest {

    @Test
    @Tag("risk-time")
    @DisplayName("AC-39: все моменты платежей, возвратов, outbox, аудита, окна подписи и порога сверки — из Clock")
    void everyInstantComesFromClock() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Instant created = Instant.parse("2031-05-06T07:08:09Z");
        fx.base.setNow(created);
        Invoice invoice = fx.openInvoice();
        fx.gateway.alwaysCharge(unavailable());
        Payment pending = fx.payments.pay(new CreatePaymentCommand(invoice.id(), "pay-1")).payment();
        assertEquals(created, pending.createdAt());
        assertEquals(created, pending.updatedAt());

        Instant early = created.plusSeconds(14 * 60 + 59);
        fx.base.setNow(early);
        assertEquals(new ReconciliationResult(0, 0, 0, 0), fx.reconciliation.reconcile());
        Instant reconciled = created.plusSeconds(15 * 60);
        fx.base.setNow(reconciled);
        fx.gateway.chargeLookup(new GatewayLookup.Found<>(new ChargeReply("ch_7", ChargeReply.Status.SUCCEEDED, null)));
        assertEquals(new ReconciliationResult(1, 1, 0, 0), fx.reconciliation.reconcile());
        Payment paid = fx.payments.getById(pending.id());
        assertEquals(created, paid.createdAt());
        assertEquals(reconciled, paid.updatedAt());
        assertEquals(reconciled, fx.invoice(invoice.id()).paidAt());
        OutboxEvent invoicePaid = fx.outboxRows.all().get(0);
        assertEquals(reconciled, invoicePaid.createdAt());
        for (AuditEvent event : fx.base.auditService.listByEntity("PAYMENT", pending.id())) {
            assertEquals(reconciled, event.occurredAt());
        }

        Instant refundedAt = reconciled.plusSeconds(60);
        fx.base.setNow(refundedAt);
        fx.gateway.alwaysRefund(FakePaymentGateway.refundCompleted("re_1", RefundReply.Status.SUCCEEDED));
        Refund refund = fx.refunds.refund(new CreateRefundCommand(pending.id(), "ref-1", "10.00")).refund();
        assertEquals(refundedAt, refund.createdAt());
        assertEquals(refundedAt, refund.updatedAt());
        assertEquals(refundedAt, fx.payments.getById(pending.id()).updatedAt());

        Instant publishedAt = refundedAt.plusSeconds(1);
        fx.base.setNow(publishedAt);
        new OutboxRelay(fx.outbox, event -> { }).publishPending();
        assertEquals(List.of(publishedAt, publishedAt),
                fx.outboxRows.all().stream().map(OutboxEvent::publishedAt).toList());

        String body = "{}";
        long nowSeconds = publishedAt.getEpochSecond();
        String fresh = PaymentTestFixture.signatureHeader(nowSeconds - 300, body);
        BillingException parsed = assertThrows(BillingException.class,
                () -> fx.webhooks.handle(fresh, body.getBytes(StandardCharsets.UTF_8)));
        assertEquals("VALIDATION", parsed.code());
        String stale = PaymentTestFixture.signatureHeader(nowSeconds - 301, body);
        BillingException refused = assertThrows(BillingException.class,
                () -> fx.webhooks.handle(stale, body.getBytes(StandardCharsets.UTF_8)));
        assertEquals("STALE_SIGNATURE", refused.code());
    }

    @Test
    @Tag("risk-time")
    @DisplayName("AC-39: в коде нет Instant.now() и System.currentTimeMillis()")
    void mainCodeNeverReadsSystemTime() {
        SourceFiles.read(Path.of("src/main/java")).forEach((file, text) -> {
            assertFalse(text.contains("Instant.now("), file);
            assertFalse(text.contains("System.currentTimeMillis("), file);
            assertFalse(text.contains("LocalDateTime.now(") || text.contains("LocalDate.now("), file);
        });
    }
}
