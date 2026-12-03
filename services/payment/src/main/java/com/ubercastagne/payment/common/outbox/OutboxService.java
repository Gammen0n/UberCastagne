package com.ubercastagne.payment.common.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ubercastagne.payment.common.correlation.Correlation;
import com.ubercastagne.payment.domain.Payment;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Writes the callback in the same transaction as the state change, so neither can exist without the other. */
@Service
public class OutboxService {

    /** CallbackEvent of the message contract (SAD section 3.4). */
    record CallbackEvent(UUID eventId, UUID orderId, String step, String outcome, int sequence, String reasonCode,
            String reason, UUID resourceId, Instant occurredAt) {
    }

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    public OutboxService(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** The caller holds the payment row lock, which makes the sequence safe to compute. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(Payment payment, String step, String outcome, String reasonCode, String reason,
            Correlation correlation) {
        int sequence = jdbc.sql("""
                SELECT coalesce(max(sequence), 0) + 1 FROM outbox WHERE order_id = :orderId AND step = :step
                """)
                .param("orderId", payment.orderId()).param("step", step)
                .query(Integer.class).single();

        UUID eventId = UUID.randomUUID();
        CallbackEvent event = new CallbackEvent(eventId, payment.orderId(), step, outcome, sequence, reasonCode, reason,
                payment.id(), Instant.now());

        jdbc.sql("""
                INSERT INTO outbox (event_id, order_id, step, sequence, callback_url, payload, correlation_id, traceparent)
                VALUES (:eventId, :orderId, :step, :sequence, :callbackUrl, CAST(:payload AS jsonb), :correlationId,
                        :traceparent)
                """)
                .param("eventId", eventId)
                .param("orderId", payment.orderId())
                .param("step", step)
                .param("sequence", sequence)
                .param("callbackUrl", payment.callbackUrl())
                .param("payload", json(event))
                .param("correlationId", correlation.id())
                .param("traceparent", correlation.traceparent())
                .update();
    }

    public java.util.Optional<String> latest(UUID orderId, String step) {
        return jdbc.sql("""
                SELECT payload::text FROM outbox WHERE order_id = :orderId AND step = :step
                ORDER BY sequence DESC LIMIT 1
                """).param("orderId", orderId).param("step", step).query(String.class).optional();
    }

    private String json(CallbackEvent event) {
        try {
            return mapper.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialise callback", e);
        }
    }
}
