package com.example.billing.testsupport;

import com.example.billing.application.ChargeReply;
import com.example.billing.application.ChargeRequest;
import com.example.billing.application.GatewayLookup;
import com.example.billing.application.GatewayResult;
import com.example.billing.application.PaymentGateway;
import com.example.billing.application.RefundReply;
import com.example.billing.application.RefundRequest;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Wraps the real gateway port and records, for every call, whether a database transaction was active and how long the
 * call took.
 */
public final class RecordingPaymentGateway implements PaymentGateway {

    public record Call(String operation, String reference, boolean insideTransaction, Duration duration) {
    }

    private final PaymentGateway delegate;
    private final List<Call> calls = new CopyOnWriteArrayList<>();

    public RecordingPaymentGateway(PaymentGateway delegate) {
        this.delegate = delegate;
    }

    @Override
    public GatewayResult<ChargeReply> charge(ChargeRequest request) {
        return record("charge", request.paymentId(), () -> delegate.charge(request));
    }

    @Override
    public GatewayResult<RefundReply> refund(RefundRequest request) {
        return record("refund", request.refundId(), () -> delegate.refund(request));
    }

    @Override
    public GatewayLookup<ChargeReply> findCharge(String paymentId) {
        return record("findCharge", paymentId, () -> delegate.findCharge(paymentId));
    }

    @Override
    public GatewayLookup<RefundReply> findRefund(String refundId) {
        return record("findRefund", refundId, () -> delegate.findRefund(refundId));
    }

    public List<Call> calls() {
        return List.copyOf(calls);
    }

    public List<Call> calls(String operation) {
        return calls.stream().filter(c -> c.operation().equals(operation)).toList();
    }

    public List<Call> callsInsideTransaction() {
        return calls.stream().filter(Call::insideTransaction).toList();
    }

    public void reset() {
        calls.clear();
    }

    private <T> T record(String operation, String reference, Supplier<T> call) {
        boolean inside = TransactionSynchronizationManager.isActualTransactionActive();
        long started = System.nanoTime();
        try {
            return call.get();
        } finally {
            calls.add(new Call(operation, reference, inside, Duration.ofNanos(System.nanoTime() - started)));
        }
    }
}
