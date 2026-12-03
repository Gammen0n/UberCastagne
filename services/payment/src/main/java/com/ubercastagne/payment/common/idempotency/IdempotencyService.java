package com.ubercastagne.payment.common.idempotency;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ubercastagne.payment.common.error.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Same key and same request: the stored response, no second effect. Same key, other request: 422 (SAD section 3.1).
 * The key is written in the caller's transaction, so a concurrent replay waits for it and an error leaves no key behind.
 */
@Service
public class IdempotencyService {

    public record StoredResponse(UUID paymentId, int status, String body) {
    }

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    public IdempotencyService(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public StoredResponse execute(UUID key, String operation, String request, Supplier<StoredResponse> action) {
        String hash = sha256(operation + "\n" + request);
        boolean first = jdbc.sql("""
                INSERT INTO idempotency_keys (key, operation, request_hash) VALUES (:key, :operation, :hash)
                ON CONFLICT (key) DO NOTHING
                """)
                .param("key", key).param("operation", operation).param("hash", hash)
                .update() == 1;

        if (!first) {
            return replay(key, hash);
        }

        StoredResponse response = action.get();
        jdbc.sql("""
                UPDATE idempotency_keys SET response_status = :status, response_body = :body
                WHERE key = :key
                """)
                .param("key", key).param("status", response.status()).param("body", response.body())
                .update();
        return response;
    }

    private StoredResponse replay(UUID key, String hash) {
        // Stored as text, so the replay is byte for byte the first answer.
        return jdbc.sql("SELECT request_hash, response_status, response_body AS body FROM idempotency_keys WHERE key = :key")
                .param("key", key)
                .query((rs, row) -> {
                    if (!hash.equals(rs.getString("request_hash"))) {
                        throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "idempotency-key-reused",
                                "Idempotency key already used",
                                "This Idempotency-Key was already used with a different request.");
                    }
                    String body = rs.getString("body");
                    return new StoredResponse(paymentId(body), rs.getInt("response_status"), body);
                })
                .single();
    }

    private UUID paymentId(String body) {
        try {
            return UUID.fromString(mapper.readTree(body).required("id").asText());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Stored response is not valid JSON", e);
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
