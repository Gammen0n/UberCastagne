package com.ubercastagne.payment.persistence;

import com.ubercastagne.payment.domain.BeneficiaryType;
import com.ubercastagne.payment.domain.Payment;
import com.ubercastagne.payment.domain.PaymentStatus;
import com.ubercastagne.payment.domain.Payout;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class PaymentRepository {

    private final JdbcClient jdbc;

    public PaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Returns false if the order already has a payment (BR-10). */
    public boolean insert(UUID id, UUID orderId, int amountCents, String currency, String paymentToken,
            Instant captureAt, String callbackUrl) {
        return jdbc.sql("""
                INSERT INTO payments (id, order_id, amount_cents, currency, provider_payment_token, capture_at, callback_url)
                VALUES (:id, :orderId, :amount, :currency, :token, :captureAt, :callbackUrl)
                ON CONFLICT (order_id) DO NOTHING
                """)
                .param("id", id)
                .param("orderId", orderId)
                .param("amount", amountCents)
                .param("currency", currency)
                .param("token", paymentToken)
                .param("captureAt", timestamp(captureAt))
                .param("callbackUrl", callbackUrl)
                .update() == 1;
    }

    public Optional<Payment> find(UUID id) {
        return jdbc.sql("SELECT * FROM payments WHERE id = :id")
                .param("id", id).query(PaymentRepository::toPayment).optional();
    }

    /** Every state change goes through this lock, so concurrent requests on one payment are serialised. */
    public Optional<Payment> lock(UUID id) {
        return jdbc.sql("SELECT * FROM payments WHERE id = :id FOR UPDATE")
                .param("id", id).query(PaymentRepository::toPayment).optional();
    }

    public void setStatus(UUID id, PaymentStatus status) {
        jdbc.sql("UPDATE payments SET status = CAST(:status AS payment_status), updated_at = now() WHERE id = :id")
                .param("id", id).param("status", status.name()).update();
    }

    public void authorised(UUID id, String authorisationId, Instant expiresAt) {
        jdbc.sql("""
                UPDATE payments
                SET status = 'AUTHORISED', provider_authorisation_id = :authorisationId,
                    authorisation_expires_at = :expiresAt, last_error = NULL, updated_at = now()
                WHERE id = :id
                """)
                .param("id", id)
                .param("authorisationId", authorisationId)
                .param("expiresAt", timestamp(expiresAt))
                .update();
    }

    public void renewed(UUID id, Instant expiresAt) {
        jdbc.sql("""
                UPDATE payments SET authorisation_expires_at = :expiresAt, last_error = NULL, updated_at = now()
                WHERE id = :id
                """)
                .param("id", id).param("expiresAt", timestamp(expiresAt)).update();
    }

    public void refunded(UUID id, int refundedCents) {
        jdbc.sql("""
                UPDATE payments SET status = 'REFUNDED', refunded_cents = :refunded, updated_at = now() WHERE id = :id
                """)
                .param("id", id).param("refunded", refundedCents).update();
    }

    public void recordError(UUID id, String error) {
        jdbc.sql("UPDATE payments SET last_error = :error, updated_at = now() WHERE id = :id")
                .param("id", id).param("error", error).update();
    }

    public void countAttempt(UUID id) {
        jdbc.sql("UPDATE payments SET attempts = attempts + 1, updated_at = now() WHERE id = :id")
                .param("id", id).update();
    }

    public void replacePaymentToken(UUID id, String paymentToken) {
        jdbc.sql("UPDATE payments SET provider_payment_token = :token, updated_at = now() WHERE id = :id")
                .param("id", id).param("token", paymentToken).update();
    }

    /**
     * Authorisations that would expire before capture. A refused renewal is not retried on the same card: it waits
     * for a new card, after which renewals resume.
     */
    public List<UUID> dueForRenewal(Instant expiringBefore) {
        return jdbc.sql("""
                SELECT p.id FROM payments p
                WHERE p.status = 'AUTHORISED'
                  AND p.authorisation_expires_at < :expiringBefore
                  AND (p.capture_at IS NULL OR p.capture_at >= p.authorisation_expires_at)
                  AND NOT EXISTS (
                    SELECT 1 FROM provider_operations o
                    WHERE o.payment_id = p.id AND o.status = 'PENDING'
                      AND o.type IN ('RENEW', 'REAUTHORISE', 'CAPTURE', 'RELEASE'))
                  AND coalesce((
                    SELECT o.status::text FROM provider_operations o
                    WHERE o.payment_id = p.id AND o.type IN ('RENEW', 'REAUTHORISE')
                    ORDER BY o.id DESC
                    LIMIT 1), '') <> 'FAILED'
                """)
                .param("expiringBefore", timestamp(expiringBefore))
                .query(UUID.class).list();
    }

    public void insertPayout(UUID id, UUID paymentId, BeneficiaryType type, UUID beneficiaryId, int amountCents,
            UUID idempotencyKey, boolean alreadyPaid) {
        jdbc.sql("""
                INSERT INTO payouts (id, payment_id, beneficiary_type, beneficiary_id, amount_cents, idempotency_key,
                                     status, paid_at)
                VALUES (:id, :paymentId, CAST(:type AS beneficiary_type), :beneficiaryId, :amount, :key,
                        CAST(:status AS payout_status), CASE WHEN :paid THEN now() END)
                """)
                .param("id", id)
                .param("paymentId", paymentId)
                .param("type", type.name())
                .param("beneficiaryId", beneficiaryId)
                .param("amount", amountCents)
                .param("key", idempotencyKey)
                .param("status", alreadyPaid ? "PAID" : "PENDING")
                .param("paid", alreadyPaid)
                .update();
    }

    public boolean hasPayouts(UUID paymentId) {
        return jdbc.sql("SELECT count(*) FROM payouts WHERE payment_id = :id")
                .param("id", paymentId).query(Long.class).single() > 0;
    }

    public Payout payout(UUID id) {
        return jdbc.sql("SELECT * FROM payouts WHERE id = :id").param("id", id)
                .query((rs, row) -> new Payout(
                        rs.getObject("id", UUID.class),
                        rs.getObject("payment_id", UUID.class),
                        BeneficiaryType.valueOf(rs.getString("beneficiary_type")),
                        rs.getObject("beneficiary_id", UUID.class),
                        rs.getInt("amount_cents")))
                .single();
    }

    public void payoutPaid(UUID id, String transferId) {
        jdbc.sql("""
                UPDATE payouts SET status = 'PAID', provider_transfer_id = :transferId, paid_at = now() WHERE id = :id
                """)
                .param("id", id).param("transferId", transferId).update();
    }

    public void payoutFailed(UUID id) {
        jdbc.sql("UPDATE payouts SET status = 'FAILED' WHERE id = :id").param("id", id).update();
    }

    public List<UUID> failedPayouts(UUID paymentId) {
        return jdbc.sql("SELECT id FROM payouts WHERE payment_id = :id AND status = 'FAILED' ORDER BY created_at, id")
                .param("id", paymentId).query(UUID.class).list();
    }

    /** A refused transfer had no effect: it starts again under a new key, the old one would replay the refusal. */
    public void retryPayout(UUID id, UUID idempotencyKey) {
        jdbc.sql("UPDATE payouts SET status = 'PENDING', idempotency_key = :key WHERE id = :id AND status = 'FAILED'")
                .param("id", id).param("key", idempotencyKey).update();
    }

    public long payoutsWithStatus(UUID paymentId, String status) {
        return jdbc.sql("""
                SELECT count(*) FROM payouts WHERE payment_id = :id AND status = CAST(:status AS payout_status)
                """)
                .param("id", paymentId).param("status", status).query(Long.class).single();
    }

    static OffsetDateTime timestamp(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static Payment toPayment(ResultSet rs, int row) throws SQLException {
        return new Payment(
                rs.getObject("id", UUID.class),
                rs.getObject("order_id", UUID.class),
                PaymentStatus.valueOf(rs.getString("status")),
                rs.getInt("amount_cents"),
                rs.getString("currency"),
                rs.getString("provider_payment_token"),
                rs.getString("provider_authorisation_id"),
                instant(rs, "authorisation_expires_at"),
                instant(rs, "capture_at"),
                rs.getInt("refunded_cents"),
                rs.getInt("attempts"),
                rs.getString("callback_url"));
    }
}
