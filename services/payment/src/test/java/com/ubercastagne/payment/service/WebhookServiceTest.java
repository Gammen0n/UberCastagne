package com.ubercastagne.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.ubercastagne.payment.common.correlation.Correlation;
import com.ubercastagne.payment.common.error.ApiException;
import com.ubercastagne.payment.config.PaymentProperties;
import com.ubercastagne.payment.domain.Operation;
import com.ubercastagne.payment.domain.OperationType;
import com.ubercastagne.payment.persistence.OperationRepository;
import com.ubercastagne.payment.provider.ProviderResult;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The provider webhook: HMAC-SHA256 signature, 5 minute replay window, duplicates (SAD section 2.3, guide 7.6). */
class WebhookServiceTest {

    private static final String SECRET = "test-webhook-secret-at-least-32-characters";
    private static final UUID KEY = UUID.randomUUID();

    private final JdbcClient jdbc = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
    private final OperationRepository operations = mock(OperationRepository.class);
    private final OperationOutcomes outcomes = mock(OperationOutcomes.class);
    private WebhookService webhooks;

    @BeforeEach
    void setUp() {
        PaymentProperties properties = new PaymentProperties(
                new PaymentProperties.Security("x".repeat(32), "issuer"),
                new PaymentProperties.Provider("http://provider", SECRET, Duration.ofMinutes(5), Duration.ofMillis(500),
                        Duration.ofSeconds(3)),
                new PaymentProperties.Callback(Set.of("order"), Duration.ofSeconds(2), 12, Duration.ofMinutes(5),
                        Duration.ofMillis(500), 50),
                new PaymentProperties.Worker(Duration.ofMillis(100), Duration.ofSeconds(30), Duration.ofSeconds(30),
                        Duration.ofHours(24), Duration.ofMinutes(1)));
        webhooks = new WebhookService(jdbc, operations, outcomes, properties,
                new ObjectMapper().registerModule(new JavaTimeModule()));
        firstDelivery(true);
    }

    private void firstDelivery(boolean first) {
        when(jdbc.sql(anyString()).param(anyString(), any()).update()).thenReturn(first ? 1 : 0);
    }

    private Operation pending(OperationType type) {
        Operation operation = new Operation(1L, UUID.randomUUID(), type, "PENDING", KEY, null, null, 1,
                new Correlation(null, null));
        when(operations.findByProviderKey(KEY)).thenReturn(Optional.of(operation));
        return operation;
    }

    private static String event(String type) {
        return """
                {"id":"evt_%s","type":"%s","idempotencyKey":"%s","authorisationId":"auth_9",
                 "expiresAt":"2026-12-10T00:00:00Z","code":"CARD_REFUSED","message":"Refused"}
                """.formatted(UUID.randomUUID(), type, KEY);
    }

    private static String sign(String body, Instant at, String secret) throws Exception {
        long t = at.getEpochSecond();
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String v1 = HexFormat.of().formatHex(mac.doFinal((t + "." + body).getBytes(StandardCharsets.UTF_8)));
        return "t=" + t + ",v1=" + v1;
    }

    private void receive(String signature, String body) {
        webhooks.receive(signature, body.getBytes(StandardCharsets.UTF_8));
    }

    private HttpStatus refusal(String signature, String body) {
        return catchThrowableOfType(ApiException.class, () -> receive(signature, body)).status();
    }

    @Test
    void aSignedAuthorisationResolvesThePendingPreAuthorisation() throws Exception {
        Operation operation = pending(OperationType.PREAUTH);
        String body = event("authorisation.authorised");

        receive(sign(body, Instant.now(), SECRET), body);

        verify(outcomes).apply(operation, new ProviderResult.Done("auth_9", Instant.parse("2026-12-10T00:00:00Z")));
    }

    @Test
    void aSignedRefusalIsAppliedAsARefusal() throws Exception {
        Operation operation = pending(OperationType.PREAUTH);
        String body = event("authorisation.refused");

        receive(sign(body, Instant.now(), SECRET), body);

        verify(outcomes).apply(operation, new ProviderResult.Refused("CARD_REFUSED", "Refused"));
    }

    @Test
    void theNewCardPreAuthorisationIsResolvedTheSameWay() throws Exception {
        Operation operation = pending(OperationType.REAUTHORISE);
        String body = event("authorisation.authorised");

        receive(sign(body, Instant.now(), SECRET), body);

        verify(outcomes).apply(eq(operation), any());
    }

    @Test
    void aSignatureMadeWithAnotherSecretIsRefused() throws Exception {
        String body = event("authorisation.authorised");

        assertThat(refusal(sign(body, Instant.now(), "another-secret-with-more-than-32-characters"), body))
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        verify(outcomes, never()).apply(any(), any());
    }

    @Test
    void aModifiedBodyIsRefused() throws Exception {
        String body = event("authorisation.authorised");
        String signature = sign(body, Instant.now(), SECRET);

        assertThat(refusal(signature, body.replace("auth_9", "auth_attacker"))).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void anOldMessageIsRefusedToPreventReplay() throws Exception {
        String body = event("authorisation.authorised");

        assertThat(refusal(sign(body, Instant.now().minus(Duration.ofMinutes(6)), SECRET), body))
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void aMessageFromTheFutureIsRefused() throws Exception {
        String body = event("authorisation.authorised");

        assertThat(refusal(sign(body, Instant.now().plus(Duration.ofMinutes(6)), SECRET), body))
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void aMissingOrMalformedSignatureIsRefused() {
        String body = event("authorisation.authorised");

        assertThat(refusal(null, body)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(refusal("", body)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(refusal("v1=abcd", body)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(refusal("t=notanumber,v1=abcd", body)).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void aDuplicateEventHasNoEffect() throws Exception {
        pending(OperationType.PREAUTH);
        firstDelivery(false);
        String body = event("authorisation.authorised");

        receive(sign(body, Instant.now(), SECRET), body);

        verify(outcomes, never()).apply(any(), any());
    }

    @Test
    void anUnknownEventTypeIsIgnored() throws Exception {
        pending(OperationType.PREAUTH);
        String body = event("transfer.paid");

        receive(sign(body, Instant.now(), SECRET), body);

        verify(outcomes, never()).apply(any(), any());
    }

    @Test
    void anEventCannotResolveAnotherKindOfOperation() throws Exception {
        pending(OperationType.CAPTURE);
        String body = event("authorisation.authorised");

        receive(sign(body, Instant.now(), SECRET), body);

        verify(outcomes, never()).apply(any(), any());
    }

    @Test
    void anEventWithoutIdIsABadRequest() throws Exception {
        String body = "{\"type\":\"authorisation.authorised\"}";

        assertThat(refusal(sign(body, Instant.now(), SECRET), body)).isEqualTo(HttpStatus.BAD_REQUEST);
    }
}
