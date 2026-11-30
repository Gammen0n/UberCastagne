package com.ubercastagne.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The contract check itself: it must reject answers that do not match openapi/payment.yaml. */
class ContractTest {

    private static final String PAYMENT = "/internal/payments/" + UUID.randomUUID();
    private static final Map<String, List<String>> JSON = Map.of("Content-Type", List.of("application/json"));
    private static final Map<String, List<String>> PROBLEM =
            Map.of("Content-Type", List.of("application/problem+json"));

    private static final String VALID_PAYMENT = """
            {"id":"%s","orderId":"%s","status":"AUTHORISED",
             "amount":{"amount":1000,"currency":"EUR"},"refunded":{"amount":0,"currency":"EUR"},"attempts":0}
            """.formatted(UUID.randomUUID(), UUID.randomUUID());

    @Test
    void aConformingAnswerPasses() {
        assertThat(Contract.check("GET", PAYMENT, 200, JSON, VALID_PAYMENT)).isEmpty();
    }

    @Test
    void anUnknownStatusValueIsRejected() {
        String body = VALID_PAYMENT.replace("AUTHORISED", "SOMETHING_ELSE");

        assertThat(Contract.check("GET", PAYMENT, 200, JSON, body)).isNotEmpty();
    }

    @Test
    void aMissingRequiredFieldIsRejected() {
        String body = "{\"id\":\"" + UUID.randomUUID() + "\"}";

        assertThat(Contract.check("GET", PAYMENT, 200, JSON, body)).isNotEmpty();
    }

    @Test
    void anUndocumentedStatusCodeIsRejected() {
        assertThat(Contract.check("GET", PAYMENT, 418, PROBLEM, "{\"status\":418}")).isNotEmpty();
    }

    @Test
    void anUnknownPathIsRejected() {
        assertThat(Contract.check("GET", "/internal/unknown", 200, JSON, "{}")).isNotEmpty();
    }
}
