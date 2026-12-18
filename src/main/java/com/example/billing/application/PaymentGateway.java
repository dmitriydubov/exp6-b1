package com.example.billing.application;

/**
 * External payment gateway. Implementations never throw on transport or protocol failures: they classify them.
 */
public interface PaymentGateway {

    GatewayResult<ChargeReply> charge(ChargeRequest request);

    GatewayResult<RefundReply> refund(RefundRequest request);

    GatewayLookup<ChargeReply> findCharge(String paymentId);

    GatewayLookup<RefundReply> findRefund(String refundId);
}
