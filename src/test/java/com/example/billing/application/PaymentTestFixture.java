package com.example.billing.application;

import com.example.billing.adapter.gateway.JacksonGatewayEventParser;
import com.example.billing.domain.Account;
import com.example.billing.domain.Invoice;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.json.JsonMapper;

/**
 * In-memory stand for gateway payments on top of {@link BillingTestFixture}: same clock (T0), same identifiers.
 */
public final class PaymentTestFixture {

    public static final Instant T0 = Instant.parse("2027-03-10T12:00:00Z");
    public static final long T0_EPOCH_SECONDS = 1_804_680_000L;
    public static final String SECRET = "local-dev-secret";
    public static final Duration STUCK_AFTER = Duration.ofMinutes(15);

    private static final AtomicInteger ORG_SEQ = new AtomicInteger();

    public final BillingTestFixture base = new BillingTestFixture();
    public final InMemoryPaymentRepository paymentRows = base.payments;
    public final InMemoryRefundRepository refundRows = new InMemoryRefundRepository();
    public final InMemoryOutboxRepository outboxRows = new InMemoryOutboxRepository();
    public final InMemoryGatewayEventRepository gatewayEventRows = new InMemoryGatewayEventRepository();
    public final FakePaymentGateway gateway = new FakePaymentGateway();
    public final RecordingSleeper sleeper = new RecordingSleeper();

    public OutboxService outbox;
    public PaymentRecorder paymentRecorder;
    public RefundRecorder refundRecorder;
    public PaymentService payments;
    public RefundService refunds;
    public ReconciliationService reconciliation;
    public WebhookService webhooks;

    private boolean planCreated;

    public PaymentTestFixture() {
        withRetry(3, Duration.ofMillis(200));
    }

    public PaymentTestFixture withRetry(int maxAttempts, Duration initialBackoff) {
        GatewayRetrier retrier = new GatewayRetrier(new RetrySettings(maxAttempts, initialBackoff), sleeper);
        outbox = new OutboxService(outboxRows, base.ids, base.clock);
        paymentRecorder = new PaymentRecorder(base.invoices, paymentRows, gatewayEventRows, outbox,
                base.auditService, base.ids, base.clock);
        refundRecorder = new RefundRecorder(paymentRows, refundRows, outbox, base.auditService, base.ids, base.clock);
        payments = new PaymentService(paymentRecorder, paymentRows, base.invoices, gateway, retrier);
        refunds = new RefundService(refundRecorder, payments, refundRows, gateway, retrier);
        reconciliation = new ReconciliationService(paymentRows, refundRows, paymentRecorder, refundRecorder, gateway,
                new ReconciliationSettings(STUCK_AFTER), base.clock);
        WebhookSettings webhookSettings = new WebhookSettings(SECRET, Duration.ofMinutes(5));
        webhooks = new WebhookService(new WebhookSignatureVerifier(webhookSettings, base.clock),
                new JacksonGatewayEventParser(JsonMapper.builder().build()), paymentRecorder, base.clock);
        return this;
    }

    /**
     * Example data of the task card: plan {@code PAY_M} × 2 seats from 2027-03-01, opening invoice total 120.50.
     */
    public Invoice openInvoice() {
        if (!planCreated) {
            base.planService.create(new CreatePlanCommand("PAY_M", "Pay monthly", "GROWTH", "MONTHLY", "60.25", 100L, "0.10"));
            planCreated = true;
        }
        Account account = base.accountService.create(
                new CreateAccountCommand("org-pay-" + ORG_SEQ.incrementAndGet(), "Org A"));
        return base.subscriptionService.create(
                new CreateSubscriptionCommand(account.id(), "PAY_M", 2, "2027-03-01")).initialInvoice();
    }

    public Invoice invoice(String id) {
        return base.invoiceService.getById(id);
    }

    public List<String> auditTypes(String entityType, String entityId) {
        return base.auditService.listByEntity(entityType, entityId).stream().map(e -> e.eventType()).toList();
    }

    public WebhookResult deliver(String body) {
        return webhooks.handle(signatureHeader(T0_EPOCH_SECONDS, body), body.getBytes(StandardCharsets.UTF_8));
    }

    public static String signatureHeader(long t, String body) {
        return "t=" + t + ",v1=" + hmac(SECRET, t + "." + body);
    }

    public static String hmac(String secret, String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    public static String chargeEvent(String eventId, String type, String chargeId, String paymentId, String occurredAt,
            String declineCode) {
        return "{\"eventId\":\"" + eventId + "\",\"type\":\"" + type + "\",\"chargeId\":\"" + chargeId
                + "\",\"merchantReference\":\"" + paymentId + "\",\"occurredAt\":\"" + occurredAt
                + "\",\"declineCode\":" + (declineCode == null ? "null" : "\"" + declineCode + "\"") + "}";
    }
}
