package com.example.billing.application;

import com.example.billing.domain.Payment;
import java.util.List;

/**
 * Pays invoices through the external gateway: records a {@code PENDING} payment, calls the gateway with retries
 * outside of any database transaction, then records the outcome. Opens no transaction itself.
 */
public class PaymentService {

    private final PaymentRecorder recorder;
    private final PaymentRepository payments;
    private final InvoiceRepository invoices;
    private final PaymentGateway gateway;
    private final GatewayRetrier retrier;

    public PaymentService(
            PaymentRecorder recorder,
            PaymentRepository payments,
            InvoiceRepository invoices,
            PaymentGateway gateway,
            GatewayRetrier retrier
    ) {
        this.recorder = recorder;
        this.payments = payments;
        this.invoices = invoices;
        this.gateway = gateway;
        this.retrier = retrier;
    }

    public PaymentWriteResult pay(CreatePaymentCommand cmd) {
        String invoiceId = InputValidator.requireKey(cmd.invoiceId(), "invoiceId");
        String key = InputValidator.requireKey(cmd.idempotencyKey(), "idempotencyKey");
        PaymentWriteResult started = recorder.start(invoiceId, key);
        if (started.replayed()) {
            return started;
        }
        Payment pending = started.payment();
        ChargeRequest request = new ChargeRequest(pending.id(), pending.invoiceId(), pending.amount());
        GatewayRetrier.Attempted<ChargeReply> attempted = retrier.call(() -> gateway.charge(request));
        ChargeOutcome outcome = GatewayOutcomes.ofCharge(attempted.result());
        PaymentTransition recorded = recorder.recordCharge(pending, outcome, attempted.attempts());
        return new PaymentWriteResult(recorded.payment(), false);
    }

    public Payment getById(String rawPaymentId) {
        String id = InputValidator.requireKey(rawPaymentId, "paymentId");
        return payments.findById(id).orElseThrow(() -> BillingException.notFound(id));
    }

    public List<Payment> listByInvoice(String rawInvoiceId) {
        String invoiceId = InputValidator.requireKey(rawInvoiceId, "invoiceId");
        if (invoices.findById(invoiceId).isEmpty()) {
            throw BillingException.notFound(invoiceId);
        }
        return payments.findByInvoice(invoiceId);
    }
}
