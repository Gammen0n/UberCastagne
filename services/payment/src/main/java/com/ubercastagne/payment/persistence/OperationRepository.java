package com.ubercastagne.payment.persistence;

import com.ubercastagne.payment.common.correlation.Correlation;
import com.ubercastagne.payment.domain.Operation;
import com.ubercastagne.payment.domain.OperationType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class OperationRepository {

    private final JdbcClient jdbc;

    public OperationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void enqueue(UUID paymentId, OperationType type, UUID providerKey, UUID payoutId, Correlation correlation) {
        jdbc.sql("""
                INSERT INTO provider_operations (payment_id, type, provider_key, payout_id, correlation_id, traceparent)
                VALUES (:paymentId, CAST(:type AS operation_type), :key, :payoutId, :correlationId, :traceparent)
                """)
                .param("paymentId", paymentId)
                .param("type", type.name())
                .param("key", providerKey)
                .param("payoutId", payoutId)
                .param("correlationId", correlation.id())
                .param("traceparent", correlation.traceparent())
                .update();
    }

    /** Cancels an authorisation that a new card replaced. It is no longer the payment's current one. */
    public void enqueueVoid(UUID paymentId, UUID providerKey, String authorisationId, Correlation correlation) {
        jdbc.sql("""
                INSERT INTO provider_operations (payment_id, type, provider_key, provider_reference, correlation_id,
                                                 traceparent)
                VALUES (:paymentId, 'VOID', :key, :reference, :correlationId, :traceparent)
                """)
                .param("paymentId", paymentId)
                .param("key", providerKey)
                .param("reference", authorisationId)
                .param("correlationId", correlation.id())
                .param("traceparent", correlation.traceparent())
                .update();
    }

    /** True when the last renewal attempt, on the current card or on a new one, was refused. */
    public boolean lastRenewalRefused(UUID paymentId) {
        return jdbc.sql("""
                SELECT status::text FROM provider_operations
                WHERE payment_id = :id AND type IN ('RENEW', 'REAUTHORISE')
                ORDER BY id DESC
                LIMIT 1
                """)
                .param("id", paymentId).query(String.class).optional()
                .map("FAILED"::equals).orElse(false);
    }

    /** Safe when several schedulers race: the partial unique index keeps a single active renewal. */
    public void enqueueRenewal(UUID paymentId, UUID providerKey) {
        jdbc.sql("""
                INSERT INTO provider_operations (payment_id, type, provider_key)
                VALUES (:paymentId, 'RENEW', :key)
                ON CONFLICT DO NOTHING
                """)
                .param("paymentId", paymentId).param("key", providerKey).update();
    }

    /**
     * Takes due operations with a lease. Operations of one payment run in creation order, so a release queued
     * behind an uncertain pre-authorisation sees its outcome first. SKIP LOCKED keeps replicas from taking the same row.
     */
    public List<Operation> claimDue(int limit, Duration lease) {
        return jdbc.sql("""
                UPDATE provider_operations o
                SET locked_until = now() + make_interval(secs => :lease), attempts = attempts + 1, updated_at = now()
                WHERE o.id IN (
                  SELECT c.id FROM provider_operations c
                  WHERE c.status = 'PENDING'
                    AND c.next_attempt_at <= now()
                    AND (c.locked_until IS NULL OR c.locked_until < now())
                    AND NOT EXISTS (
                      SELECT 1 FROM provider_operations e
                      WHERE e.payment_id = c.payment_id AND e.status = 'PENDING' AND e.id < c.id)
                  ORDER BY c.next_attempt_at
                  LIMIT :limit
                  FOR UPDATE SKIP LOCKED)
                RETURNING o.*
                """)
                .param("lease", lease.toSeconds())
                .param("limit", limit)
                .query(OperationRepository::toOperation)
                .list();
    }

    public Optional<Operation> lock(long id) {
        return jdbc.sql("SELECT * FROM provider_operations WHERE id = :id FOR UPDATE")
                .param("id", id).query(OperationRepository::toOperation).optional();
    }

    public Optional<Operation> findByProviderKey(UUID key) {
        return jdbc.sql("SELECT * FROM provider_operations WHERE provider_key = :key")
                .param("key", key).query(OperationRepository::toOperation).optional();
    }

    public boolean hasActive(UUID paymentId, Collection<OperationType> types) {
        return jdbc.sql("""
                SELECT count(*) FROM provider_operations
                WHERE payment_id = :id AND status = 'PENDING' AND type::text IN (:types)
                """)
                .param("id", paymentId)
                .param("types", types.stream().map(Enum::name).toList())
                .query(Long.class).single() > 0;
    }

    /** Succeeds only if the pre-authorisation never reached the provider, so nothing can be held there. */
    public boolean cancelUnsentPreauth(UUID paymentId) {
        return jdbc.sql("""
                UPDATE provider_operations SET status = 'CANCELLED', updated_at = now()
                WHERE payment_id = :id AND type = 'PREAUTH' AND status = 'PENDING' AND attempts = 0
                """)
                .param("id", paymentId).update() == 1;
    }

    public void finish(long id, String status) {
        jdbc.sql("""
                UPDATE provider_operations
                SET status = CAST(:status AS operation_status), locked_until = NULL, updated_at = now()
                WHERE id = :id
                """)
                .param("id", id).param("status", status).update();
    }

    public void retryLater(long id, Duration delay) {
        jdbc.sql("""
                UPDATE provider_operations
                SET next_attempt_at = now() + make_interval(secs => :delay), locked_until = NULL, updated_at = now()
                WHERE id = :id
                """)
                .param("id", id).param("delay", delay.toMillis() / 1000.0).update();
    }

    /** Same as retryLater, for an attempt that never left the service (open breaker, full bulkhead). */
    public void retryLaterNotAttempted(long id, Duration delay) {
        jdbc.sql("""
                UPDATE provider_operations
                SET attempts = attempts - 1, next_attempt_at = now() + make_interval(secs => :delay),
                    locked_until = NULL, updated_at = now()
                WHERE id = :id
                """)
                .param("id", id).param("delay", delay.toMillis() / 1000.0).update();
    }

    private static Operation toOperation(ResultSet rs, int row) throws SQLException {
        return new Operation(
                rs.getLong("id"),
                rs.getObject("payment_id", UUID.class),
                OperationType.valueOf(rs.getString("type")),
                rs.getString("status"),
                rs.getObject("provider_key", UUID.class),
                rs.getObject("payout_id", UUID.class),
                rs.getString("provider_reference"),
                rs.getInt("attempts"),
                new Correlation(rs.getString("correlation_id"), rs.getString("traceparent")));
    }
}
