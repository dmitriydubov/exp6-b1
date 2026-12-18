package com.example.billing.application;

/**
 * Parsed gateway refund body (response to a refund or to a refund status query).
 */
public record RefundReply(
        String refundId,
        Status status
) {

    public enum Status {
        SUCCEEDED,
        FAILED
    }
}
