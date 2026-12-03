package com.ubercastagne.catalogue;

import com.ubercastagne.security.BackendClient;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.time.Duration;

@Component
class BookingCallbacks {
    private final JdbcClient jdbc;
    private final BackendClient http;

    BookingCallbacks(JdbcClient jdbc, @Value("${castagne.auth.internal-secret:}") String secret) {
        this.jdbc = jdbc;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(1));
        factory.setReadTimeout(Duration.ofSeconds(2));
        http = new BackendClient(RestClient.builder().requestFactory(factory).build(), "catalogue", secret);
    }

    @Scheduled(fixedDelay = 300)
    void send() {
        jdbc.sql("""
                UPDATE outbox SET attempts = attempts + 1,
                    next_attempt_at = now() + make_interval(secs => greatest(5, least(300, power(2, attempts)::int)))
                WHERE id = (SELECT id FROM outbox WHERE status = 'PENDING' AND next_attempt_at <= now()
                            ORDER BY next_attempt_at, id LIMIT 1 FOR UPDATE SKIP LOCKED)
                RETURNING id, callback_url, payload::text, attempts
                """).query((row, i) -> new Event(row.getLong("id"), row.getString("callback_url"),
                row.getString("payload"), row.getInt("attempts"))).optional().ifPresent(this::send);
    }

    private void send(Event event) {
        try {
            if (http.post(URI.create(event.callback()), null, event.payload(), null).retrieve()
                    .toBodilessEntity().getStatusCode().value() != 204) {
                throw new IllegalStateException("Order did not acknowledge the event");
            }
            jdbc.sql("UPDATE outbox SET status = 'SENT' WHERE id = :id").param("id", event.id()).update();
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(BookingCallbacks.class).warn("Booking callback {} failed on attempt {}",
                    event.id(), event.attempts());
            if (event.attempts() >= 12) {
                jdbc.sql("UPDATE outbox SET status = 'DEAD' WHERE id = :id AND status = 'PENDING'")
                        .param("id", event.id()).update();
            }
        }
    }

    record Event(long id, String callback, String payload, int attempts) {}
}
