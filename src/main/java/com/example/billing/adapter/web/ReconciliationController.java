package com.example.billing.adapter.web;

import com.example.billing.adapter.web.PaymentApiViews.ReconciliationView;
import com.example.billing.application.ReconciliationService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * HTTP endpoint that runs one reconciliation of stuck payments and refunds on demand.
 */
@RestController
public class ReconciliationController {

    private final ReconciliationService reconciliation;

    public ReconciliationController(ReconciliationService reconciliation) {
        this.reconciliation = reconciliation;
    }

    @PostMapping("/api/payments/reconcile")
    public ReconciliationView reconcile() {
        return PaymentViewMapper.toReconciliationView(reconciliation.reconcile());
    }
}
