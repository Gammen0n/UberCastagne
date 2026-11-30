package com.ubercastagne.payment.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ubercastagne.payment.common.error.ApiException;
import com.ubercastagne.payment.common.error.Problems;
import com.ubercastagne.payment.config.PaymentProperties;
import com.ubercastagne.payment.domain.OperationType;
import com.ubercastagne.payment.persistence.OperationRepository;
import com.ubercastagne.payment.provider.ProviderResult;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Late results of pre-authorisations the provider answered with 202. A lost webhook is not a problem: the worker asks
 * again with the same key and gets the same result.
 */
@Service
public class WebhookService {

    public static final String SIGNATURE_HEADER = "X-Provider-Signature";

    private static final Logger log = LoggerFactory.getLogger(WebhookService.class);

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ProviderEvent(String id, String type, UUID idempotencyKey, String authorisationId, Instant expiresAt,
            String code, String message) {
    }

    private final JdbcClient jdbc;
    private final OperationRepository operations;
    private final OperationOutcomes outcomes;
    private final PaymentProperties properties;
    private final ObjectMapper mapper;

    public WebhookService(JdbcClient jdbc, OperationRepository operations, OperationOutcomes outcomes,
            PaymentProperties properties, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.operations = operations;
        this.outcomes = outcomes;
        this.properties = properties;
        this.mapper = mapper;
    }

    @Transactional
    public void receive(String signature, byte[] body) {
        verify(signature, body);
        ProviderEvent event = parse(body);

        boolean first = jdbc.sql("INSERT INTO provider_events (event_id) VALUES (:id) ON CONFLICT DO NOTHING")
                .param("id", event.id()).update() == 1;
        if (!first) {
            return;
        }

        ProviderResult result = switch (String.valueOf(event.type())) {
            case "authorisation.authorised" -> new ProviderResult.Done(event.authorisationId(), event.expiresAt());
            case "authorisation.refused" -> new ProviderResult.Refused(event.code(), event.message());
            default -> null;
        };
        if (result == null) {
            log.info("Ignoring provider event of type {}", event.type());
            return;
        }
        operations.findByProviderKey(event.idempotencyKey())
                .filter(operation -> operation.type() == OperationType.PREAUTH
                        || operation.type() == OperationType.REAUTHORISE)
                .ifPresentOrElse(
                        operation -> outcomes.apply(operation, result),
                        () -> log.warn("Provider event {} matches no pre-authorisation", event.id()));
    }

    private ProviderEvent parse(byte[] body) {
        try {
            ProviderEvent event = mapper.readValue(body, ProviderEvent.class);
            if (event.id() == null || event.id().isBlank()) {
                throw Problems.badRequest("invalid-webhook", "Invalid webhook", "The event has no id.");
            }
            return event;
        } catch (IOException e) {
            throw Problems.badRequest("invalid-webhook", "Invalid webhook", "The event could not be read.");
        }
    }

    /** Header format: t=<epoch seconds>,v1=<hex HMAC-SHA256 of "t.body">. The timestamp limits replays. */
    private void verify(String header, byte[] body) {
        if (header == null) {
            throw invalidSignature();
        }
        String timestamp = null;
        String received = null;
        for (String part : header.split(",")) {
            if (part.startsWith("t=")) {
                timestamp = part.substring(2);
            } else if (part.startsWith("v1=")) {
                received = part.substring(3);
            }
        }
        if (timestamp == null || received == null || !isRecent(timestamp)) {
            throw invalidSignature();
        }
        byte[] expected = sign(timestamp, body).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expected, received.getBytes(StandardCharsets.UTF_8))) {
            throw invalidSignature();
        }
    }

    private boolean isRecent(String timestamp) {
        try {
            Duration age = Duration.between(Instant.ofEpochSecond(Long.parseLong(timestamp)), Instant.now()).abs();
            return age.compareTo(properties.provider().webhookTolerance()) <= 0;
        } catch (NumberFormatException | java.time.DateTimeException e) {
            return false;
        }
    }

    private String sign(String timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(properties.provider().webhookSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ApiException invalidSignature() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "invalid-signature", "Invalid signature",
                "The webhook signature is missing, invalid or too old.");
    }
}
