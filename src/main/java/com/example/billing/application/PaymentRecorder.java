package com.example.billing.application;

import com.example.billing.domain.GatewayEvent;
import com.example.billing.domain.GatewayEventType;
import com.example.billing.domain.Invoice;
import com.example.billing.domain.InvoiceStatus;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentPolicy;
import com.example.billing.domain.PaymentStatus;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.transaction.annotation.Transactional;

/**
 * Short database transactions of the payment flow; the gateway is never called from here.
 *
 * <p>Every step that changes an invoice or decides the fate of its payment first locks the invoice row. A payment leaves
 * {@code PENDING} only through a conditional update, so the gateway response, the webhook and reconciliation change
 * its status at most once, and the step that loses writes nothing else.
 */
public class PaymentRecorder {

    private static final String ENTITY_PAYMENT = "PAYMENT";
    private static final String ENTITY_INVOICE = "INVOICE";

    private final InvoiceRepository invoices;
    private final PaymentRepository payments;
    private final GatewayEventRepository gatewayEvents;
    private final OutboxService outbox;
    private final AuditService audit;
    private final IdGenerator ids;
    private final Clock clock;

    public PaymentRecorder(
            InvoiceRepository invoices,
            PaymentRepository payments,
            GatewayEventRepository gatewayEvents,
            OutboxService outbox,
            AuditService audit,
            IdGenerator ids,
            Clock clock
    ) {
        this.invoices = invoices;
        this.payments = payments;
        this.gatewayEvents = gatewayEvents;
        this.outbox = outbox;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
    }

    /**
     * Records a new {@code PENDING} payment for the full invoice total, or returns the payment already created with
     * this key. Order of refusals: unknown invoice, replay, invoice not {@code OPEN}, another payment in progress.
     */
    @Transactional
    public PaymentWriteResult start(String invoiceId, String idempotencyKey) {
        Invoice invoice = lockInvoice(invoiceId);
        Optional<Payment> existing = payments.findByInvoiceAndKey(invoiceId, idempotencyKey);
        if (existing.isPresent()) {
            return new PaymentWriteResult(existing.get(), true);
        }
        if (invoice.status() != InvoiceStatus.OPEN) {
            throw BillingException.unprocessable("INVOICE_NOT_OPEN", invoice.status().name());
        }
        Optional<Payment> inProgress = payments.findPendingByInvoice(invoiceId);
        if (inProgress.isPresent()) {
            throw BillingException.conflict("PAYMENT_IN_PROGRESS", inProgress.get().id());
        }
        Payment created = PaymentPolicy.newPending(ids.nextId(), invoice, idempotencyKey, clock.instant());
        if (!payments.insertIfAbsent(created)) {
            Payment raced = payments.findByInvoiceAndKey(invoiceId, idempotencyKey)
                    .orElseThrow(() -> BillingException.conflict("IDEMPOTENCY_CONFLICT", idempotencyKey));
            return new PaymentWriteResult(raced, true);
        }
        return new PaymentWriteResult(created, false);
    }

    /**
     * Records the outcome of gateway calls or of a status query; {@code attempts} is {@code null} to keep the count.
     */
    @Transactional
    public PaymentTransition recordCharge(Payment payment, ChargeOutcome outcome, Integer attempts) {
        Invoice invoice = lockInvoice(payment.invoiceId());
        Payment current = reload(payment.id());
        return transition(invoice, current, outcome, attempts);
    }

    /**
     * Applies a verified webhook event in one transaction; the event is stored first, so a redelivery is a duplicate.
     */
    @Transactional
    public WebhookOutcome applyGatewayEvent(GatewayEvent event) {
        if (!gatewayEvents.insertIfAbsent(event)) {
            return WebhookOutcome.DUPLICATE;
        }
        Optional<Payment> target = payments.findById(event.merchantReference());
        if (target.isEmpty()) {
            return WebhookOutcome.UNKNOWN_PAYMENT;
        }
        Invoice invoice = lockInvoice(target.get().invoiceId());
        Payment current = reload(target.get().id());
        ChargeOutcome outcome = event.type() == GatewayEventType.CHARGE_SUCCEEDED
                ? new ChargeOutcome.Succeeded(event.chargeId(), event.occurredAt())
                : new ChargeOutcome.Failed(event.chargeId(), PaymentPolicy.declineReason(event.declineCode()));
        return transition(invoice, current, outcome, null).applied()
                ? WebhookOutcome.APPLIED
                : WebhookOutcome.ALREADY_FINAL;
    }

    private PaymentTransition transition(Invoice invoice, Payment current, ChargeOutcome outcome, Integer attempts) {
        if (current.status() != PaymentStatus.PENDING) {
            return new PaymentTransition(current, false);
        }
        Instant now = clock.instant();
        return switch (outcome) {
            case ChargeOutcome.Succeeded succeeded -> succeed(invoice, current, succeeded, attempts, now);
            case ChargeOutcome.Failed failed -> fail(current, failed, attempts, now);
            case ChargeOutcome.Pending pending -> keepPending(current, pending, attempts, now);
            case ChargeOutcome.Unchanged ignored -> new PaymentTransition(current, false);
        };
    }

    private PaymentTransition succeed(
            Invoice invoice,
            Payment current,
            ChargeOutcome.Succeeded outcome,
            Integer attempts,
            Instant now
    ) {
        Payment updated = PaymentPolicy.succeeded(current, outcome.chargeId(), attempts, now);
        if (!payments.updateIfPending(updated)) {
            return closedElsewhere(current.id());
        }
        Instant paidAt = outcome.paidAt() == null ? now : outcome.paidAt();
        boolean invoicePaid = invoices.updateStatusIfOpen(invoice.id(), InvoiceStatus.PAID, paidAt);
        if (invoicePaid) {
            outbox.invoicePaid(invoice, updated, paidAt);
        }
        audit.append(ENTITY_PAYMENT, updated.id(), "PAYMENT_SUCCEEDED",
                "invoiceId=" + updated.invoiceId() + ",amount=" + updated.amount() + ",chargeId=" + updated.chargeId());
        if (invoicePaid) {
            audit.append(ENTITY_INVOICE, invoice.id(), "INVOICE_PAID", "total=" + invoice.total());
        }
        return new PaymentTransition(updated, true);
    }

    private PaymentTransition fail(Payment current, ChargeOutcome.Failed outcome, Integer attempts, Instant now) {
        Payment updated = PaymentPolicy.failed(current, outcome.chargeId(), outcome.reason(), attempts, now);
        if (!payments.updateIfPending(updated)) {
            return closedElsewhere(current.id());
        }
        outbox.paymentFailed(updated);
        return new PaymentTransition(updated, true);
    }

    private PaymentTransition keepPending(Payment current, ChargeOutcome.Pending outcome, Integer attempts, Instant now) {
        Payment updated = PaymentPolicy.stillPending(current, outcome.chargeId(), attempts, now);
        if (!payments.updateIfPending(updated)) {
            return closedElsewhere(current.id());
        }
        return new PaymentTransition(updated, false);
    }

    private PaymentTransition closedElsewhere(String paymentId) {
        return new PaymentTransition(reload(paymentId), false);
    }

    private Invoice lockInvoice(String invoiceId) {
        return invoices.findByIdForUpdate(invoiceId).orElseThrow(() -> BillingException.notFound(invoiceId));
    }

    private Payment reload(String paymentId) {
        return payments.findById(paymentId).orElseThrow(() -> BillingException.notFound(paymentId));
    }
}
