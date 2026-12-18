package com.example.billing.application;

import com.example.billing.domain.Invoice;
import com.example.billing.domain.InvoiceStatus;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface InvoiceRepository {

    Optional<Invoice> findById(String id);

    /**
     * Reads the invoice and locks its row until the end of the current transaction.
     */
    Optional<Invoice> findByIdForUpdate(String id);

    List<Invoice> findByAccount(String accountId);

    List<Invoice> findBySubscription(String subscriptionId);

    void insert(Invoice invoice);

    void updateStatus(String id, InvoiceStatus status, Instant paidAt);

    /**
     * Moves an {@code OPEN} invoice to {@code status}; returns {@code false} when the invoice is not {@code OPEN}.
     */
    boolean updateStatusIfOpen(String id, InvoiceStatus status, Instant paidAt);
}
