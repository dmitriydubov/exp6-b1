package com.example.billing.application;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.Consumer;

/**
 * Scriptable gateway port: each operation answers from its script first, then with its default.
 */
public final class FakePaymentGateway implements PaymentGateway {

    public final List<ChargeRequest> charges = new ArrayList<>();
    public final List<RefundRequest> refunds = new ArrayList<>();
    public final List<String> chargeLookups = new ArrayList<>();
    public final List<String> refundLookups = new ArrayList<>();

    private final Deque<GatewayResult<ChargeReply>> chargeScript = new ArrayDeque<>();
    private final Deque<GatewayResult<RefundReply>> refundScript = new ArrayDeque<>();
    private GatewayResult<ChargeReply> chargeDefault = chargeCompleted("ch_1", ChargeReply.Status.SUCCEEDED, null);
    private GatewayResult<RefundReply> refundDefault = refundCompleted("re_1", RefundReply.Status.SUCCEEDED);
    private GatewayLookup<ChargeReply> chargeLookup = new GatewayLookup.NotFound<>();
    private GatewayLookup<RefundReply> refundLookup = new GatewayLookup.NotFound<>();
    private Consumer<ChargeRequest> onCharge = request -> { };
    private Consumer<RefundRequest> onRefund = request -> { };

    public static GatewayResult<ChargeReply> chargeCompleted(String chargeId, ChargeReply.Status status, String code) {
        return new GatewayResult.Completed<>(new ChargeReply(chargeId, status, code));
    }

    public static GatewayResult<RefundReply> refundCompleted(String refundId, RefundReply.Status status) {
        return new GatewayResult.Completed<>(new RefundReply(refundId, status));
    }

    public static <T> GatewayResult<T> rejected(int status) {
        return new GatewayResult.Rejected<>(status);
    }

    public static <T> GatewayResult<T> unavailable() {
        return new GatewayResult.Transient<>("HTTP 503");
    }

    @SafeVarargs
    public final FakePaymentGateway scriptCharges(GatewayResult<ChargeReply>... results) {
        chargeScript.addAll(List.of(results));
        return this;
    }

    public FakePaymentGateway alwaysCharge(GatewayResult<ChargeReply> result) {
        chargeDefault = result;
        return this;
    }

    @SafeVarargs
    public final FakePaymentGateway scriptRefunds(GatewayResult<RefundReply>... results) {
        refundScript.addAll(List.of(results));
        return this;
    }

    public FakePaymentGateway alwaysRefund(GatewayResult<RefundReply> result) {
        refundDefault = result;
        return this;
    }

    public FakePaymentGateway chargeLookup(GatewayLookup<ChargeReply> lookup) {
        chargeLookup = lookup;
        return this;
    }

    public FakePaymentGateway refundLookup(GatewayLookup<RefundReply> lookup) {
        refundLookup = lookup;
        return this;
    }

    /**
     * Runs while the charge call is "in flight", e.g. to let another path close the payment meanwhile.
     */
    public FakePaymentGateway onCharge(Consumer<ChargeRequest> action) {
        onCharge = action;
        return this;
    }

    public FakePaymentGateway onRefund(Consumer<RefundRequest> action) {
        onRefund = action;
        return this;
    }

    public int callCount() {
        return charges.size() + refunds.size() + chargeLookups.size() + refundLookups.size();
    }

    @Override
    public GatewayResult<ChargeReply> charge(ChargeRequest request) {
        charges.add(request);
        onCharge.accept(request);
        GatewayResult<ChargeReply> scripted = chargeScript.poll();
        return scripted != null ? scripted : chargeDefault;
    }

    @Override
    public GatewayResult<RefundReply> refund(RefundRequest request) {
        refunds.add(request);
        onRefund.accept(request);
        GatewayResult<RefundReply> scripted = refundScript.poll();
        return scripted != null ? scripted : refundDefault;
    }

    @Override
    public GatewayLookup<ChargeReply> findCharge(String paymentId) {
        chargeLookups.add(paymentId);
        return chargeLookup;
    }

    @Override
    public GatewayLookup<RefundReply> findRefund(String refundId) {
        refundLookups.add(refundId);
        return refundLookup;
    }
}
