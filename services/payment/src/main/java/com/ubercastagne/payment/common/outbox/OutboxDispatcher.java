package com.ubercastagne.payment.common.outbox;

import com.ubercastagne.payment.common.Backoff;
import com.ubercastagne.payment.common.correlation.CorrelationFilter;
import com.ubercastagne.payment.common.correlation.TraceParent;
import com.ubercastagne.payment.config.PaymentProperties;
import com.ubercastagne.payment.config.ServiceTokens;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/** Delivers callbacks at least once. Only a 204 counts as an acknowledgement (SAD section 3.4). */
@Component
public class OutboxDispatcher {

    private static final Logger log = LoggerFactory.getLogger(OutboxDispatcher.class);
    private static final long CLAIM_LEASE_SECONDS = 30;

    private record Pending(long id, String url, String payload, int attempts, String correlationId,
            String traceparent) {
    }

    private final JdbcClient jdbc;
    private final RestClient client;
    private final ServiceTokens tokens;
    private final PaymentProperties properties;
    private final Counter deadCallbacks;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public OutboxDispatcher(JdbcClient jdbc, ServiceTokens tokens, PaymentProperties properties,
            MeterRegistry registry) {
        this.jdbc = jdbc;
        this.tokens = tokens;
        this.properties = properties;
        this.deadCallbacks = registry.counter("callback.dead");
        // Exposed as outbox_pending (guide, section 10.1): callbacks not yet acknowledged by Order.
        Gauge.builder("outbox.pending", this::pending).register(registry);

        Duration timeout = properties.callback().timeout();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(timeout)
                .build());
        factory.setReadTimeout(timeout);
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    @Scheduled(fixedDelayString = "${payment.callback.poll-interval}")
    void dispatch() throws InterruptedException {
        List<Pending> due = claim();
        if (!due.isEmpty()) {
            executor.invokeAll(due.stream().map(pending -> (java.util.concurrent.Callable<Void>) () -> {
                deliver(pending);
                return null;
            }).toList());
        }
    }

    /** Moves next_attempt_at forward as a lease, so another replica does not send the same rows. */
    private List<Pending> claim() {
        return jdbc.sql("""
                UPDATE outbox o
                SET attempts = attempts + 1, next_attempt_at = now() + make_interval(secs => :lease)
                WHERE o.id IN (
                  SELECT id FROM outbox
                  WHERE status = 'PENDING' AND next_attempt_at <= now()
                  ORDER BY id
                  LIMIT :limit
                  FOR UPDATE SKIP LOCKED)
                RETURNING o.id, o.callback_url, o.payload::text AS payload, o.attempts, o.correlation_id, o.traceparent
                """)
                .param("lease", CLAIM_LEASE_SECONDS)
                .param("limit", properties.callback().batchSize())
                .query((rs, row) -> new Pending(rs.getLong("id"), rs.getString("callback_url"), rs.getString("payload"),
                        rs.getInt("attempts"), rs.getString("correlation_id"), rs.getString("traceparent")))
                .list();
    }

    private void deliver(Pending pending) {
        if (send(pending)) {
            jdbc.sql("UPDATE outbox SET status = 'SENT' WHERE id = :id").param("id", pending.id()).update();
        } else if (pending.attempts() >= properties.callback().maxAttempts()) {
            jdbc.sql("UPDATE outbox SET status = 'DEAD' WHERE id = :id").param("id", pending.id()).update();
            deadCallbacks.increment();
            log.error("Callback {} abandoned after {} attempts", pending.id(), pending.attempts());
        } else {
            Duration delay = Backoff.after(pending.attempts(), properties.callback().maxBackoff());
            jdbc.sql("UPDATE outbox SET next_attempt_at = now() + make_interval(secs => :delay) WHERE id = :id")
                    .param("id", pending.id()).param("delay", delay.toMillis() / 1000.0).update();
        }
    }

    private boolean send(Pending pending) {
        try {
            RestClient.RequestBodySpec request = client.post().uri(pending.url())
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.current())
                    .header(TraceParent.HEADER, TraceParent.child(pending.traceparent()))
                    .contentType(MediaType.APPLICATION_JSON);
            if (pending.correlationId() != null) {
                request = request.header(CorrelationFilter.HEADER, pending.correlationId());
            }
            return request.body(pending.payload())
                    .exchange((req, response) -> response.getStatusCode().value() == 204);
        } catch (RestClientException | IllegalArgumentException e) {
            log.warn("Callback {} not delivered: {}", pending.id(), e.getMessage());
            return false;
        }
    }

    private double pending() {
        return jdbc.sql("SELECT count(*) FROM outbox WHERE status = 'PENDING'").query(Long.class).single();
    }

    @PreDestroy
    void stop() {
        executor.shutdown();
    }
}
