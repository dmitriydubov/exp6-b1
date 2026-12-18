package com.example.billing.application;

import com.example.billing.domain.Money;
import com.example.billing.domain.Refund;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface RefundRepository {

    Optional<Refund> findById(String id);

    Optional<Refund> findByPaymentAndKey(String paymentId, String idempotencyKey);

    /**
     * Refunds of the payment in creation order.
     */
    List<Refund> findByPayment(String paymentId);

    Money sumPendingAmount(String paymentId);

    /**
     * Up to {@code limit} {@code PENDING} refunds created at or before {@code cutoff}, in creation order.
     */
    List<Refund> findStuckPending(Instant cutoff, int limit);

    boolean insertIfAbsent(Refund refund);

    /**
     * Persists the outcome of a {@code PENDING} refund; returns {@code false} when the refund is no longer pending.
     */
    boolean updateIfPending(Refund updated);
}
