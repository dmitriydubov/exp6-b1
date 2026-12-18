package com.example.billing.application;

import com.example.billing.domain.Money;
import com.example.billing.domain.Refund;
import com.example.billing.domain.RefundStatus;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * In-memory refund port; insertion order stands for {@code seq}.
 */
public final class InMemoryRefundRepository implements RefundRepository {

    private final Map<String, Refund> rows = new LinkedHashMap<>();
    private Refund closedConcurrentlyBy;

    @Override
    public Optional<Refund> findById(String id) {
        return Optional.ofNullable(rows.get(id));
    }

    @Override
    public Optional<Refund> findByPaymentAndKey(String paymentId, String idempotencyKey) {
        return rows.values().stream()
                .filter(r -> r.paymentId().equals(paymentId) && r.idempotencyKey().equals(idempotencyKey))
                .findFirst();
    }

    @Override
    public List<Refund> findByPayment(String paymentId) {
        return rows.values().stream().filter(r -> r.paymentId().equals(paymentId)).toList();
    }

    @Override
    public Money sumPendingAmount(String paymentId) {
        Money sum = Money.ZERO;
        for (Refund refund : rows.values()) {
            if (refund.paymentId().equals(paymentId) && refund.status() == RefundStatus.PENDING) {
                sum = sum.add(refund.amount());
            }
        }
        return sum;
    }

    @Override
    public List<Refund> findStuckPending(Instant cutoff, int limit) {
        return rows.values().stream()
                .filter(r -> r.status() == RefundStatus.PENDING && !r.createdAt().isAfter(cutoff))
                .limit(limit)
                .toList();
    }

    @Override
    public boolean insertIfAbsent(Refund refund) {
        if (rows.containsKey(refund.id())
                || findByPaymentAndKey(refund.paymentId(), refund.idempotencyKey()).isPresent()) {
            return false;
        }
        rows.put(refund.id(), refund);
        return true;
    }

    @Override
    public boolean updateIfPending(Refund updated) {
        if (closedConcurrentlyBy != null) {
            rows.put(closedConcurrentlyBy.id(), closedConcurrentlyBy);
            closedConcurrentlyBy = null;
            return false;
        }
        Refund current = rows.get(updated.id());
        if (current == null || current.status() != RefundStatus.PENDING) {
            return false;
        }
        rows.put(updated.id(), updated);
        return true;
    }

    /**
     * The next conditional update finds the refund already closed by another path, stored as {@code winner}.
     */
    public void simulateClosedConcurrently(Refund winner) {
        this.closedConcurrentlyBy = winner;
    }

    public List<Refund> all() {
        return new ArrayList<>(rows.values());
    }
}
