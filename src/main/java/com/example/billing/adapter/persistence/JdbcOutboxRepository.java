package com.example.billing.adapter.persistence;

import com.example.billing.application.OutboxRepository;
import com.example.billing.domain.OutboxEvent;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Relational persistence adapter for the transactional outbox; {@code seq} is assigned by the database.
 */
public class JdbcOutboxRepository implements OutboxRepository {

    private static final String INSERT_COLUMNS = "id, aggregate_type, aggregate_id, event_type, payload, created_at";

    private final JdbcClient jdbc;

    public JdbcOutboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void append(OutboxEvent event) {
        JdbcRepositorySupport.insertRow(
                jdbc,
                "outbox_events",
                INSERT_COLUMNS,
                event.id(),
                event.aggregateType(),
                event.aggregateId(),
                event.eventType(),
                event.payload(),
                JdbcRepositorySupport.toUtc(event.createdAt())
        );
    }

    @Override
    public List<OutboxEvent> findUnpublished(int limit) {
        String sql = "SELECT id, seq, aggregate_type, aggregate_id, event_type, payload, created_at, published_at "
                + "FROM outbox_events WHERE published_at IS NULL ORDER BY seq ASC LIMIT :limit";
        return JdbcRepositorySupport.queryList(jdbc, sql, Map.of("limit", limit), JdbcOutboxRepository::mapEvent);
    }

    @Override
    public boolean markPublished(String id, Instant publishedAt) {
        String sql = "UPDATE outbox_events SET published_at = :publishedAt WHERE id = :id AND published_at IS NULL";
        return JdbcRepositorySupport.execute(jdbc, sql, JdbcRepositorySupport.params(
                "publishedAt", JdbcRepositorySupport.toUtc(publishedAt), "id", id)) == 1;
    }

    private static OutboxEvent mapEvent(ResultSet rs) throws SQLException {
        return new OutboxEvent(
                rs.getString("id"),
                rs.getLong("seq"),
                rs.getString("aggregate_type"),
                rs.getString("aggregate_id"),
                rs.getString("event_type"),
                rs.getString("payload"),
                JdbcRepositorySupport.readInstant(rs, "created_at"),
                JdbcRepositorySupport.readInstant(rs, "published_at")
        );
    }
}
