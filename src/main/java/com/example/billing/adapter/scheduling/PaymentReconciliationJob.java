package com.example.billing.adapter.scheduling;

import com.example.billing.application.ReconciliationService;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs reconciliation of stuck payments and refunds every {@code billing.payments.reconcile-interval}; the first run
 * comes one interval after start-up.
 */
public class PaymentReconciliationJob {

    private final ReconciliationService reconciliation;

    public PaymentReconciliationJob(ReconciliationService reconciliation) {
        this.reconciliation = reconciliation;
    }

    @Scheduled(
            fixedDelayString = "${billing.payments.reconcile-interval}",
            initialDelayString = "${billing.payments.reconcile-interval}"
    )
    public void run() {
        reconciliation.reconcile();
    }
}
