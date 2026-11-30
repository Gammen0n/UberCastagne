package com.ubercastagne.payment.job;

import com.ubercastagne.payment.config.PaymentProperties;
import com.ubercastagne.payment.persistence.OperationRepository;
import com.ubercastagne.payment.persistence.PaymentRepository;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class Maintenance {

    private final PaymentRepository payments;
    private final OperationRepository operations;
    private final JdbcClient jdbc;
    private final PaymentProperties properties;

    public Maintenance(PaymentRepository payments, OperationRepository operations, JdbcClient jdbc,
            PaymentProperties properties) {
        this.payments = payments;
        this.operations = operations;
        this.jdbc = jdbc;
        this.properties = properties;
    }

    /** A pre-authorisation that would expire before the capture is renewed shortly before it expires (ADR-06). */
    @Scheduled(fixedDelayString = "${payment.worker.renewal-scan-interval}")
    void renewAuthorisations() {
        Instant limit = Instant.now().plus(properties.worker().renewalMargin());
        for (UUID paymentId : payments.dueForRenewal(limit)) {
            operations.enqueueRenewal(paymentId, UUID.randomUUID());
        }
    }

    @Scheduled(fixedDelayString = "PT1H")
    void purgeIdempotencyKeys() {
        jdbc.sql("DELETE FROM idempotency_keys WHERE expires_at < now()").update();
    }
}
