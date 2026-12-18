package com.example.billing.adapter.persistence;

import com.example.billing.application.PaymentRepository;
import com.example.billing.domain.Money;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Relational persistence adapter for gateway payments; lists are ordered by the insertion sequence {@code seq}.
 */
public class JdbcPaymentRepository implements PaymentRepository {

    private static final String COLUMNS = "id, invoice_id, account_id, idempotency_key, amount, refunded_amount, "
            + "status, charge_id, failure_reason, attempts, created_at, updated_at";
    private static final String SELECT = "SELECT " + COLUMNS + " FROM payments";

    private final JdbcClient jdbc;

    public JdbcPaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<Payment> findById(String id) {
        return JdbcRepositorySupport.queryOptional(jdbc, SELECT + " WHERE id = :id", Map.of("id", id),
                JdbcPaymentRepository::mapPayment);
    }

    @Override
    public Optional<Payment> findByIdForUpdate(String id) {
        return JdbcRepositorySupport.queryOptional(jdbc, SELECT + " WHERE id = :id FOR UPDATE", Map.of("id", id),
                JdbcPaymentRepository::mapPayment);
    }

    @Override
    public Optional<Payment> findByInvoiceAndKey(String invoiceId, String idempotencyKey) {
        String sql = SELECT + " WHERE invoice_id = :invoiceId AND idempotency_key = :key";
        return JdbcRepositorySupport.queryOptional(jdbc, sql,
                JdbcRepositorySupport.params("invoiceId", invoiceId, "key", idempotencyKey),
                JdbcPaymentRepository::mapPayment);
    }

    @Override
    public Optional<Payment> findPendingByInvoice(String invoiceId) {
        String sql = SELECT + " WHERE invoice_id = :invoiceId AND status = 'PENDING' ORDER BY seq ASC LIMIT 1";
        return JdbcRepositorySupport.queryOptional(jdbc, sql, Map.of("invoiceId", invoiceId),
                JdbcPaymentRepository::mapPayment);
    }

    @Override
    public List<Payment> findByInvoice(String invoiceId) {
        String sql = SELECT + " WHERE invoice_id = :invoiceId ORDER BY seq ASC";
        return JdbcRepositorySupport.queryList(jdbc, sql, Map.of("invoiceId", invoiceId),
                JdbcPaymentRepository::mapPayment);
    }

    @Override
    public List<Payment> findStuckPending(Instant cutoff, int limit) {
        String sql = SELECT + " WHERE status = 'PENDING' AND created_at <= :cutoff ORDER BY seq ASC LIMIT :limit";
        return JdbcRepositorySupport.queryList(jdbc, sql,
                JdbcRepositorySupport.params("cutoff", JdbcRepositorySupport.toUtc(cutoff), "limit", limit),
                JdbcPaymentRepository::mapPayment);
    }

    @Override
    public boolean insertIfAbsent(Payment payment) {
        return JdbcRepositorySupport.tryInsertRow(
                jdbc,
                "payments",
                COLUMNS,
                payment.id(),
                payment.invoiceId(),
                payment.accountId(),
                payment.idempotencyKey(),
                payment.amount().asBigDecimal(),
                payment.refundedAmount().asBigDecimal(),
                payment.status().name(),
                payment.chargeId(),
                payment.failureReason(),
                payment.attempts(),
                JdbcRepositorySupport.toUtc(payment.createdAt()),
                JdbcRepositorySupport.toUtc(payment.updatedAt())
        );
    }

    @Override
    public boolean updateIfPending(Payment updated) {
        String sql = "UPDATE payments SET status = :status, charge_id = :chargeId, failure_reason = :reason, "
                + "attempts = :attempts, updated_at = :updatedAt WHERE id = :id AND status = 'PENDING'";
        return JdbcRepositorySupport.execute(jdbc, sql, JdbcRepositorySupport.params(
                "status", updated.status().name(),
                "chargeId", updated.chargeId(),
                "reason", updated.failureReason(),
                "attempts", updated.attempts(),
                "updatedAt", JdbcRepositorySupport.toUtc(updated.updatedAt()),
                "id", updated.id()
        )) == 1;
    }

    @Override
    public boolean updateRefundTotals(Payment updated) {
        String sql = "UPDATE payments SET refunded_amount = :refunded, status = :status, updated_at = :updatedAt "
                + "WHERE id = :id AND status IN ('SUCCEEDED', 'PARTIALLY_REFUNDED')";
        return JdbcRepositorySupport.execute(jdbc, sql, JdbcRepositorySupport.params(
                "refunded", updated.refundedAmount().asBigDecimal(),
                "status", updated.status().name(),
                "updatedAt", JdbcRepositorySupport.toUtc(updated.updatedAt()),
                "id", updated.id()
        )) == 1;
    }

    private static Payment mapPayment(ResultSet rs) throws SQLException {
        return new Payment(
                rs.getString("id"),
                rs.getString("invoice_id"),
                rs.getString("account_id"),
                rs.getString("idempotency_key"),
                Money.ofDecimal(rs.getBigDecimal("amount")),
                Money.ofDecimal(rs.getBigDecimal("refunded_amount")),
                PaymentStatus.valueOf(rs.getString("status")),
                rs.getString("charge_id"),
                rs.getString("failure_reason"),
                rs.getInt("attempts"),
                JdbcRepositorySupport.readInstant(rs, "created_at"),
                JdbcRepositorySupport.readInstant(rs, "updated_at")
        );
    }
}
