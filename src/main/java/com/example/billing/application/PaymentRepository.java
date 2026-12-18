package com.example.billing.application;

import com.example.billing.domain.Payment;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface PaymentRepository {

    Optional<Payment> findById(String id);

    /**
     * Reads the payment and locks its row until the end of the current transaction.
     */
    Optional<Payment> findByIdForUpdate(String id);

    Optional<Payment> findByInvoiceAndKey(String invoiceId, String idempotencyKey);

    Optional<Payment> findPendingByInvoice(String invoiceId);

    /**
     * Payments of the invoice in creation order.
     */
    List<Payment> findByInvoice(String invoiceId);

    /**
     * Up to {@code limit} {@code PENDING} payments created at or before {@code cutoff}, in creation order.
     */
    List<Payment> findStuckPending(Instant cutoff, int limit);

    boolean insertIfAbsent(Payment payment);

    /**
     * Persists the outcome of a {@code PENDING} payment; returns {@code false} when the payment is no longer pending.
     */
    boolean updateIfPending(Payment updated);

    /**
     * Persists refund totals and status of a payment that is still refundable; returns {@code false} otherwise.
     */
    boolean updateRefundTotals(Payment updated);
}
