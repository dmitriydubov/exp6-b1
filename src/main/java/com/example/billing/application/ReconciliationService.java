package com.example.billing.application;

import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentStatus;
import com.example.billing.domain.Refund;
import com.example.billing.domain.RefundStatus;
import java.time.Clock;
import java.time.Instant;

/**
 * Closes payments and refunds stuck in {@code PENDING}: one status query per record and run, outside of any database
 * transaction, then the same outcome step as the gateway response. Payments are checked before refunds.
 */
public class ReconciliationService {

    public static final int BATCH_LIMIT = 100;

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final PaymentRecorder paymentRecorder;
    private final RefundRecorder refundRecorder;
    private final PaymentGateway gateway;
    private final ReconciliationSettings settings;
    private final Clock clock;

    public ReconciliationService(
            PaymentRepository payments,
            RefundRepository refunds,
            PaymentRecorder paymentRecorder,
            RefundRecorder refundRecorder,
            PaymentGateway gateway,
            ReconciliationSettings settings,
            Clock clock
    ) {
        this.payments = payments;
        this.refunds = refunds;
        this.paymentRecorder = paymentRecorder;
        this.refundRecorder = refundRecorder;
        this.gateway = gateway;
        this.settings = settings;
        this.clock = clock;
    }

    public ReconciliationResult reconcile() {
        Instant cutoff = clock.instant().minus(settings.stuckAfter());
        Tally tally = new Tally();
        for (Payment payment : payments.findStuckPending(cutoff, BATCH_LIMIT)) {
            tally.checked++;
            ChargeOutcome outcome = GatewayOutcomes.ofChargeLookup(gateway.findCharge(payment.id()));
            if (outcome instanceof ChargeOutcome.Unchanged) {
                tally.countUnchanged(isPending(payment));
            } else {
                PaymentTransition recorded = paymentRecorder.recordCharge(payment, outcome, null);
                tally.count(recorded.applied(), recorded.payment().status() == PaymentStatus.SUCCEEDED,
                        recorded.payment().status() == PaymentStatus.PENDING);
            }
        }
        for (Refund refund : refunds.findStuckPending(cutoff, BATCH_LIMIT)) {
            tally.checked++;
            RefundOutcome outcome = GatewayOutcomes.ofRefundLookup(gateway.findRefund(refund.id()));
            if (outcome instanceof RefundOutcome.Unchanged) {
                tally.countUnchanged(isPending(refund));
            } else {
                RefundTransition recorded = refundRecorder.recordRefund(refund, outcome);
                tally.count(recorded.applied(), recorded.refund().status() == RefundStatus.SUCCEEDED,
                        recorded.refund().status() == RefundStatus.PENDING);
            }
        }
        return new ReconciliationResult(tally.checked, tally.succeeded, tally.failed, tally.stillPending);
    }

    private boolean isPending(Payment payment) {
        return payments.findById(payment.id()).map(p -> p.status() == PaymentStatus.PENDING).orElse(false);
    }

    private boolean isPending(Refund refund) {
        return refunds.findById(refund.id()).map(r -> r.status() == RefundStatus.PENDING).orElse(false);
    }

    private static final class Tally {
        private int checked;
        private int succeeded;
        private int failed;
        private int stillPending;

        private void countUnchanged(boolean pending) {
            if (pending) {
                stillPending++;
            }
        }

        private void count(boolean applied, boolean nowSucceeded, boolean nowPending) {
            if (applied) {
                if (nowSucceeded) {
                    succeeded++;
                } else {
                    failed++;
                }
            } else if (nowPending) {
                stillPending++;
            }
        }
    }
}
