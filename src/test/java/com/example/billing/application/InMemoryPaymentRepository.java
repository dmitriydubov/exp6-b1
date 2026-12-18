package com.example.billing.application;

import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentStatus;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * In-memory payment port; insertion order stands for {@code seq}. Can simulate a concurrent close of a payment
 * between the step's read and its conditional update.
 */
public final class InMemoryPaymentRepository implements PaymentRepository {

    private final Map<String, Payment> rows = new LinkedHashMap<>();
    private Payment closedConcurrentlyBy;

    @Override
    public Optional<Payment> findById(String id) {
        return Optional.ofNullable(rows.get(id));
    }

    @Override
    public Optional<Payment> findByIdForUpdate(String id) {
        return findById(id);
    }

    @Override
    public Optional<Payment> findByInvoiceAndKey(String invoiceId, String idempotencyKey) {
        return rows.values().stream()
                .filter(p -> p.invoiceId().equals(invoiceId) && p.idempotencyKey().equals(idempotencyKey))
                .findFirst();
    }

    @Override
    public Optional<Payment> findPendingByInvoice(String invoiceId) {
        return rows.values().stream()
                .filter(p -> p.invoiceId().equals(invoiceId) && p.status() == PaymentStatus.PENDING)
                .findFirst();
    }

    @Override
    public List<Payment> findByInvoice(String invoiceId) {
        return rows.values().stream().filter(p -> p.invoiceId().equals(invoiceId)).toList();
    }

    @Override
    public List<Payment> findStuckPending(Instant cutoff, int limit) {
        return rows.values().stream()
                .filter(p -> p.status() == PaymentStatus.PENDING && !p.createdAt().isAfter(cutoff))
                .limit(limit)
                .toList();
    }

    @Override
    public boolean insertIfAbsent(Payment payment) {
        if (rows.containsKey(payment.id())
                || findByInvoiceAndKey(payment.invoiceId(), payment.idempotencyKey()).isPresent()) {
            return false;
        }
        rows.put(payment.id(), payment);
        return true;
    }

    @Override
    public boolean updateIfPending(Payment updated) {
        if (closedConcurrentlyBy != null) {
            rows.put(closedConcurrentlyBy.id(), closedConcurrentlyBy);
            closedConcurrentlyBy = null;
            return false;
        }
        Payment current = rows.get(updated.id());
        if (current == null || current.status() != PaymentStatus.PENDING) {
            return false;
        }
        rows.put(updated.id(), updated);
        return true;
    }

    @Override
    public boolean updateRefundTotals(Payment updated) {
        Payment current = rows.get(updated.id());
        if (current == null || (current.status() != PaymentStatus.SUCCEEDED
                && current.status() != PaymentStatus.PARTIALLY_REFUNDED)) {
            return false;
        }
        rows.put(updated.id(), updated);
        return true;
    }

    /**
     * The next conditional update finds the payment already closed by another path, stored as {@code winner}.
     */
    public void simulateClosedConcurrently(Payment winner) {
        this.closedConcurrentlyBy = winner;
    }

    public void put(Payment payment) {
        rows.put(payment.id(), payment);
    }

    public List<Payment> all() {
        return new ArrayList<>(rows.values());
    }
}
