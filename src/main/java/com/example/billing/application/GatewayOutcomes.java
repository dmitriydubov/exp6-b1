package com.example.billing.application;

import com.example.billing.domain.PaymentPolicy;

/**
 * Translates classified gateway answers into the outcomes recorded for payments and refunds.
 */
final class GatewayOutcomes {

    private GatewayOutcomes() {
    }

    static ChargeOutcome ofCharge(GatewayResult<ChargeReply> result) {
        return switch (result) {
            case GatewayResult.Completed<ChargeReply> completed -> ofReply(completed.reply(), false);
            case GatewayResult.Rejected<ChargeReply> rejected ->
                    new ChargeOutcome.Failed(null, PaymentPolicy.rejectionReason(rejected.httpStatus()));
            case GatewayResult.Transient<ChargeReply> ignored -> new ChargeOutcome.Pending(null);
        };
    }

    static ChargeOutcome ofChargeLookup(GatewayLookup<ChargeReply> lookup) {
        return switch (lookup) {
            case GatewayLookup.Found<ChargeReply> found -> ofReply(found.reply(), true);
            case GatewayLookup.NotFound<ChargeReply> ignored ->
                    new ChargeOutcome.Failed(null, PaymentPolicy.NOT_CHARGED);
            case GatewayLookup.Unavailable<ChargeReply> ignored -> new ChargeOutcome.Unchanged();
        };
    }

    static RefundOutcome ofRefund(GatewayResult<RefundReply> result) {
        return switch (result) {
            case GatewayResult.Completed<RefundReply> completed -> ofReply(completed.reply());
            case GatewayResult.Rejected<RefundReply> rejected ->
                    new RefundOutcome.Failed(null, PaymentPolicy.rejectionReason(rejected.httpStatus()));
            case GatewayResult.Transient<RefundReply> ignored -> new RefundOutcome.Unchanged();
        };
    }

    static RefundOutcome ofRefundLookup(GatewayLookup<RefundReply> lookup) {
        return switch (lookup) {
            case GatewayLookup.Found<RefundReply> found -> ofReply(found.reply());
            case GatewayLookup.NotFound<RefundReply> ignored ->
                    new RefundOutcome.Failed(null, PaymentPolicy.NOT_REFUNDED);
            case GatewayLookup.Unavailable<RefundReply> ignored -> new RefundOutcome.Unchanged();
        };
    }

    private static ChargeOutcome ofReply(ChargeReply reply, boolean lookup) {
        return switch (reply.status()) {
            case SUCCEEDED -> new ChargeOutcome.Succeeded(reply.chargeId(), null);
            case DECLINED -> new ChargeOutcome.Failed(reply.chargeId(), PaymentPolicy.declineReason(reply.declineCode()));
            case PENDING -> lookup ? new ChargeOutcome.Unchanged() : new ChargeOutcome.Pending(reply.chargeId());
        };
    }

    private static RefundOutcome ofReply(RefundReply reply) {
        return switch (reply.status()) {
            case SUCCEEDED -> new RefundOutcome.Succeeded(reply.refundId());
            case FAILED -> new RefundOutcome.Failed(reply.refundId(), PaymentPolicy.REFUND_FAILED);
        };
    }
}
