package com.example.billing.application;

import java.time.Instant;

/**
 * What a step should record for a {@code PENDING} payment.
 */
public sealed interface ChargeOutcome {

    /**
     * Charge succeeded; {@code paidAt} of the invoice, or {@code null} for the step's {@code clock.instant()}.
     */
    record Succeeded(String chargeId, Instant paidAt) implements ChargeOutcome {
    }

    record Failed(String chargeId, String reason) implements ChargeOutcome {
    }

    /**
     * Outcome still unknown: the payment stays {@code PENDING}, remembering the charge id when it is known.
     */
    record Pending(String chargeId) implements ChargeOutcome {
    }

    /**
     * Nothing to record.
     */
    record Unchanged() implements ChargeOutcome {
    }
}
