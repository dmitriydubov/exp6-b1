package com.example.billing.application;

/**
 * Parsed gateway charge body (response to a charge or to a charge status query).
 */
public record ChargeReply(
        String chargeId,
        Status status,
        String declineCode
) {

    public enum Status {
        SUCCEEDED,
        PENDING,
        DECLINED
    }
}
