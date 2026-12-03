package com.ubercastagne.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

/** The whole service against the real schema (applied by Flyway at startup), with provider and Order on real sockets. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
// Spring Boot turns metrics export off in tests; the Prometheus endpoint is part of what is tested here.
@AutoConfigureObservability
class PaymentFlowIT {

    private static final String JWT_SECRET = "test-service-jwt-secret-at-least-32-characters";
    private static final String WEBHOOK_SECRET = "test-webhook-secret-at-least-32-characters";
    private static final String ISSUER = "ubercastagne-internal";
    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17.6-alpine");
    private static final FakeHttp FAKE;

    static {
        POSTGRES.start();
        try {
            FAKE = new FakeHttp();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("payment.security.jwt-secret", () -> JWT_SECRET);
        registry.add("payment.provider.webhook-secret", () -> WEBHOOK_SECRET);
        registry.add("payment.provider.base-url", FAKE::url);
        registry.add("payment.callback.allowed-hosts", () -> "localhost");
        registry.add("payment.callback.max-attempts", () -> 2);
        registry.add("payment.callback.poll-interval", () -> "PT0.05S");
        registry.add("payment.worker.poll-interval", () -> "PT0.05S");
        registry.add("payment.worker.max-backoff", () -> "1s");
        registry.add("payment.worker.renewal-scan-interval", () -> "PT0.2S");
        registry.add("resilience4j.circuitbreaker.instances.provider.sliding-window-size", () -> 4);
        registry.add("resilience4j.circuitbreaker.instances.provider.minimum-number-of-calls", () -> 4);
        registry.add("resilience4j.circuitbreaker.instances.provider.wait-duration-in-open-state", () -> "1s");
    }

    @Autowired
    private ObjectMapper mapper;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private CircuitBreakerRegistry breakers;
    @LocalServerPort
    private int port;
    @LocalManagementPort
    private int managementPort;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void reset() {
        FAKE.reset();
        breakers.circuitBreaker("provider").reset();
    }

    @AfterAll
    static void stop() {
        POSTGRES.stop();
        System.out.println("Contract: " + Contract.CHECKED.get() + " responses checked against openapi/payment.yaml");
    }

    // --- nominal workflow -------------------------------------------------------------------------------------

    @Test
    void wholeLifecycleFromPreAuthorisationToPayouts() throws Exception {
        UUID orderId = UUID.randomUUID();
        Response created = create(orderId, 10000, "tok_ok", UUID.randomUUID());
        assertThat(created.status).isEqualTo(202);
        assertThat(created.location).isEqualTo("/internal/payments/" + created.json.get("id").asText());
        String id = created.json.get("id").asText();

        awaitStatus(id, "AUTHORISED");
        JsonNode authorised = awaitCallback(orderId, "PREAUTH", "AUTHORISED");
        assertThat(authorised.get("sequence").asInt()).isEqualTo(1);
        assertThat(authorised.get("resourceId").asText()).isEqualTo(id);
        assertThat(FAKE.callbackAuthorizations.getFirst()).startsWith("Bearer ");

        assertThat(post(id, "capture", null, UUID.randomUUID()).status).isEqualTo(202);
        awaitStatus(id, "CAPTURED");
        awaitCallback(orderId, "CAPTURE", "CAPTURED");

        String shares = """
                {"shares":[
                  {"beneficiaryType":"FIGHTER","beneficiaryId":"%s","amount":{"amount":7000,"currency":"EUR"}},
                  {"beneficiaryType":"VENUE","beneficiaryId":"%s","amount":{"amount":2000,"currency":"EUR"}},
                  {"beneficiaryType":"PLATFORM","amount":{"amount":1000,"currency":"EUR"}}]}
                """.formatted(UUID.randomUUID(), UUID.randomUUID());
        assertThat(post(id, "payouts", shares, UUID.randomUUID()).status).isEqualTo(202);
        awaitStatus(id, "PAID_OUT");
        awaitCallback(orderId, "PAYOUT", "PAID_OUT");
        assertThat(FAKE.transfers).hasValue(3);
    }

    @Test
    void cardRefusedEndsThePaymentAndTellsOrderWhy() throws Exception {
        UUID orderId = UUID.randomUUID();
        String id = create(orderId, 5000, "tok_refused", UUID.randomUUID()).json.get("id").asText();

        awaitStatus(id, "REFUSED");
        JsonNode event = awaitCallback(orderId, "PREAUTH", "REFUSED");
        assertThat(event.get("reasonCode").asText()).isEqualTo("CARD_REFUSED");
        assertThat(event.get("reason").asText()).isEqualTo("The card was refused.");

        // The saga compensates everything it knows about: this must not fail on a refused payment.
        assertThat(post(id, "release", null, UUID.randomUUID()).status).isEqualTo(202);
        awaitCallback(orderId, "RELEASE", "RELEASED");
    }

    @Test
    void releaseFreesAnAuthorisedPayment() throws Exception {
        UUID orderId = UUID.randomUUID();
        String id = authorised(orderId);

        assertThat(post(id, "release", null, UUID.randomUUID()).status).isEqualTo(202);
        awaitStatus(id, "RELEASED");
        awaitCallback(orderId, "RELEASE", "RELEASED");

        // Repeated compensation with another key: accepted, no second effect.
        assertThat(post(id, "release", null, UUID.randomUUID()).status).isEqualTo(202);
        assertThat(post(id, "capture", null, UUID.randomUUID()).status).isEqualTo(409);
    }

    @Test
    void refundReturnsTheCapturedAmountAndBlocksPayouts() throws Exception {
        UUID orderId = UUID.randomUUID();
        String id = captured(orderId, 8000);

        assertThat(post(id, "release", null, UUID.randomUUID()).status).isEqualTo(409);
        assertThat(post(id, "refund", null, UUID.randomUUID()).status).isEqualTo(202);
        awaitStatus(id, "REFUNDED");
        awaitCallback(orderId, "REFUND", "REFUNDED");
        assertThat(get(id).json.at("/refunded/amount").asInt()).isEqualTo(8000);

        String shares = "{\"shares\":[{\"beneficiaryType\":\"PLATFORM\",\"amount\":{\"amount\":8000,\"currency\":\"EUR\"}}]}";
        assertThat(post(id, "payouts", shares, UUID.randomUUID()).status).isEqualTo(409);
    }

    @Test
    void sharesMustAddUpToTheCapturedAmount() throws Exception {
        String id = captured(UUID.randomUUID(), 10000);
        String shares = "{\"shares\":[{\"beneficiaryType\":\"PLATFORM\",\"amount\":{\"amount\":9999,\"currency\":\"EUR\"}}]}";

        Response response = post(id, "payouts", shares, UUID.randomUUID());

        assertThat(response.status).isEqualTo(400);
        assertThat(response.json.get("detail").asText()).contains("9999", "10000");
        assertThat(response.json.get("correlationId").asText()).isNotBlank();
        assertThat(FAKE.transfers).hasValue(0);
    }

    // --- idempotency ------------------------------------------------------------------------------------------

    /** Regression of experiment E8 (2026-11-30): the replay must be the first answer byte for byte. */
    @Test
    @Tag("regression")
    void sameKeyAndBodyReplaysTheResponseWithNoSecondEffect() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID key = UUID.randomUUID();
        Response first = create(orderId, 3000, "tok_ok", key);
        Response replay = create(orderId, 3000, "tok_ok", key);

        assertThat(replay.status).isEqualTo(202);
        // Byte for byte, not only the same JSON content (experiment E8).
        assertThat(replay.body).isEqualTo(first.body);
        awaitStatus(first.json.get("id").asText(), "AUTHORISED");
        assertThat(FAKE.authorisationEffects).hasValue(1);
        assertThat(count("payments WHERE order_id = '" + orderId + "'")).isEqualTo(1);
    }

    @Test
    void sameKeyWithAnotherBodyIsRejected() throws Exception {
        UUID key = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        create(orderId, 3000, "tok_ok", key);

        assertThat(create(orderId, 3001, "tok_ok", key).status).isEqualTo(422);
    }

    @Test
    void concurrentReplaysProduceOnePayment() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID key = UUID.randomUUID();

        List<Response> responses = concurrently(8, () -> create(orderId, 4000, "tok_ok", key));

        assertThat(responses).allMatch(response -> response.status == 202);
        assertThat(responses.stream().map(response -> response.json.get("id").asText()).distinct()).hasSize(1);
        awaitStatus(responses.getFirst().json.get("id").asText(), "AUTHORISED");
        assertThat(FAKE.authorisationEffects).hasValue(1);
    }

    @Test
    void anOrderCannotHaveTwoPayments() throws Exception {
        UUID orderId = UUID.randomUUID();
        create(orderId, 3000, "tok_ok", UUID.randomUUID());

        assertThat(create(orderId, 3000, "tok_ok", UUID.randomUUID()).status).isEqualTo(409);
    }

    // --- concurrent transitions -------------------------------------------------------------------------------

    @Test
    void captureAndReleaseRacingEndInExactlyOneOutcome() throws Exception {
        for (int round = 0; round < 10; round++) {
            String id = authorised(UUID.randomUUID());

            List<Callable<Response>> calls = List.of(
                    () -> post(id, "capture", null, UUID.randomUUID()),
                    () -> post(id, "release", null, UUID.randomUUID()));
            List<Response> responses = run(calls);

            assertThat(responses.stream().filter(response -> response.status == 202)).hasSize(1);
            assertThat(responses.stream().filter(response -> response.status == 409)).hasSize(1);
            String expected = responses.getFirst().status == 202 ? "CAPTURED" : "RELEASED";
            awaitStatus(id, expected);
        }
    }

    @Test
    void concurrentCapturesChargeOnce() throws Exception {
        String id = authorised(UUID.randomUUID());

        List<Response> responses = concurrently(6, () -> post(id, "capture", null, UUID.randomUUID()));

        assertThat(responses.stream().filter(response -> response.status == 202)).hasSize(1);
        awaitStatus(id, "CAPTURED");
        assertThat(count("provider_operations WHERE type = 'CAPTURE' AND payment_id = '" + id + "'")).isEqualTo(1);
    }

    // --- provider failures ------------------------------------------------------------------------------------

    @Test
    void providerOutageLeavesThePaymentPendingThenResumesWithOneAuthorisation() throws Exception {
        FAKE.providerStatus.set(503);
        UUID orderId = UUID.randomUUID();
        String id = create(orderId, 6000, "tok_ok", UUID.randomUUID()).json.get("id").asText();

        awaitStatus(id, "PENDING_PROVIDER");
        JsonNode pending = awaitCallback(orderId, "PREAUTH", "PENDING");
        assertThat(pending.get("reasonCode").asText()).isEqualTo("PROVIDER_UNAVAILABLE");

        FAKE.providerStatus.set(0);
        awaitStatus(id, "AUTHORISED");
        JsonNode authorised = awaitCallback(orderId, "PREAUTH", "AUTHORISED");
        assertThat(authorised.get("sequence").asInt()).isGreaterThan(pending.get("sequence").asInt());
        assertThat(FAKE.authorisationEffects).hasValue(1);
    }

    @Test
    void circuitBreakerStopsCallingAFailingProvider() throws Exception {
        FAKE.providerStatus.set(503);
        for (int i = 0; i < 4; i++) {
            create(UUID.randomUUID(), 1000, "tok_ok", UUID.randomUUID());
        }

        await().atMost(TIMEOUT).until(() ->
                breakers.circuitBreaker("provider").getState() == io.github.resilience4j.circuitbreaker.CircuitBreaker.State.OPEN);
        int callsWhenOpen = FAKE.providerCalls.get();

        // A new payment during the outage does not reach the provider and is reported as pending.
        UUID orderId = UUID.randomUUID();
        create(orderId, 1000, "tok_ok", UUID.randomUUID());
        awaitCallback(orderId, "PREAUTH", "PENDING");
        assertThat(FAKE.providerCalls.get() - callsWhenOpen).isLessThanOrEqualTo(3);
        FAKE.providerStatus.set(0);
    }

    @Test
    void releaseDuringAnOutageWaitsForTheUncertainPreAuthorisationSoNothingStaysHeld() throws Exception {
        FAKE.providerStatus.set(503);
        UUID orderId = UUID.randomUUID();
        String id = create(orderId, 6000, "tok_ok", UUID.randomUUID()).json.get("id").asText();
        awaitStatus(id, "PENDING_PROVIDER");

        assertThat(post(id, "release", null, UUID.randomUUID()).status).isEqualTo(202);
        assertThat(get(id).json.get("status").asText()).isEqualTo("PENDING_PROVIDER");

        FAKE.providerStatus.set(0);
        awaitStatus(id, "RELEASED");
        awaitCallback(orderId, "RELEASE", "RELEASED");
    }

    @Test
    void lateResultArrivesBySignedWebhookAndDuplicatesAreIgnored() throws Exception {
        FAKE.providerStatus.set(202);
        UUID orderId = UUID.randomUUID();
        UUID key = UUID.randomUUID();
        String id = create(orderId, 2500, "tok_ok", key).json.get("id").asText();
        await().atMost(TIMEOUT).until(() -> FAKE.providerCalls.get() >= 1);

        String event = """
                {"id":"evt_%s","type":"authorisation.authorised","idempotencyKey":"%s",
                 "authorisationId":"auth_late","expiresAt":"2099-01-01T00:00:00Z"}
                """.formatted(UUID.randomUUID(), key);

        assertThat(webhook(event, "t=1,v1=00").status).isEqualTo(401);
        assertThat(webhook(event, sign(event, Instant.now().minusSeconds(3600))).status).isEqualTo(401);
        assertThat(get(id).json.get("status").asText()).isEqualTo("REQUESTED");

        assertThat(webhook(event, sign(event, Instant.now())).status).isEqualTo(200);
        assertThat(webhook(event, sign(event, Instant.now())).status).isEqualTo(200);

        awaitStatus(id, "AUTHORISED");
        awaitCallback(orderId, "PREAUTH", "AUTHORISED");
        assertThat(count("outbox WHERE order_id = '" + orderId + "' AND step = 'PREAUTH'")).isEqualTo(1);
    }

    // --- callbacks --------------------------------------------------------------------------------------------

    @Test
    void callbackIsRetriedUntilAcknowledged() throws Exception {
        FAKE.callbackStatus.set(503);
        UUID orderId = UUID.randomUUID();
        String id = create(orderId, 2000, "tok_ok", UUID.randomUUID()).json.get("id").asText();
        awaitStatus(id, "AUTHORISED");
        await().atMost(TIMEOUT).until(() -> outboxAttempts(orderId) >= 1);

        FAKE.callbackStatus.set(204);

        awaitCallback(orderId, "PREAUTH", "AUTHORISED");
    }

    @Test
    void callbackIsMarkedDeadAfterTheLastAttempt() throws Exception {
        FAKE.callbackStatus.set(500);
        UUID orderId = UUID.randomUUID();
        create(orderId, 2000, "tok_ok", UUID.randomUUID());

        await().atMost(TIMEOUT).until(() ->
                count("outbox WHERE order_id = '" + orderId + "' AND status = 'DEAD'") == 1);
    }

    // --- new card after a refused renewal, payouts sent again --------------------------------------------------

    @Test
    void aNewCardReplacesAnAuthorisationWhoseRenewalWasRefused() throws Exception {
        // The first authorisation expires within the renewal margin, and its renewal is refused.
        FAKE.authorisationExpiresAt.set(Instant.now().plus(Duration.ofHours(1)).toString());
        FAKE.refuseRenewals.set(true);
        UUID orderId = UUID.randomUUID();
        UUID firstKey = UUID.randomUUID();
        String id = create(orderId, 10000, "tok_ok", firstKey).json.get("id").asText();

        JsonNode refused = awaitCallback(orderId, "PREAUTH_RENEWAL", "REFUSED");
        assertThat(refused.get("reasonCode").asText()).isEqualTo("RENEWAL_REFUSED");
        assertThat(get(id).json.get("status").asText()).isEqualTo("AUTHORISED");

        FAKE.authorisationExpiresAt.set("2099-01-01T00:00:00Z");
        UUID newCardKey = UUID.randomUUID();
        Response replaced = request("POST", "/internal/payments/" + id + "/payment-method",
                "{\"paymentToken\":\"tok_new_card\"}", newCardKey, serviceToken());
        assertThat(replaced.status).isEqualTo(202);

        JsonNode renewed = awaitCallback(orderId, "PREAUTH_RENEWAL", "AUTHORISED");
        assertThat(renewed.get("sequence").asInt()).isGreaterThan(refused.get("sequence").asInt());
        // Nothing stays held on the old card, and the payment now relies on the new authorisation.
        await().atMost(TIMEOUT).until(() -> FAKE.cancelledAuthorisations.contains("auth_" + firstKey));
        assertThat(count("payments WHERE id = '" + id + "' AND provider_authorisation_id = 'auth_" + newCardKey
                + "' AND provider_payment_token = 'tok_new_card'")).isEqualTo(1);

        assertThat(post(id, "capture", null, UUID.randomUUID()).status).isEqualTo(202);
        awaitStatus(id, "CAPTURED");
    }

    @Test
    void aNewCardIsOnlyAcceptedAfterARefusedRenewal() throws Exception {
        String id = authorised(UUID.randomUUID());

        Response response = request("POST", "/internal/payments/" + id + "/payment-method",
                "{\"paymentToken\":\"tok_new_card\"}", UUID.randomUUID(), serviceToken());

        assertThat(response.status).isEqualTo(409);
        assertThat(FAKE.authorisationEffects).hasValue(1);
    }

    @Test
    void refusedPayoutsCanBeSentAgain() throws Exception {
        UUID orderId = UUID.randomUUID();
        String id = captured(orderId, 10000);
        assertThat(post(id, "payouts/retry", null, UUID.randomUUID()).status).isEqualTo(409);

        FAKE.refuseTransfers.set(true);
        String shares = """
                {"shares":[
                  {"beneficiaryType":"FIGHTER","beneficiaryId":"%s","amount":{"amount":7000,"currency":"EUR"}},
                  {"beneficiaryType":"PLATFORM","amount":{"amount":3000,"currency":"EUR"}}]}
                """.formatted(UUID.randomUUID());
        assertThat(post(id, "payouts", shares, UUID.randomUUID()).status).isEqualTo(202);
        awaitCallback(orderId, "PAYOUT", "FAILED");
        assertThat(get(id).json.get("status").asText()).isEqualTo("CAPTURED");

        FAKE.refuseTransfers.set(false);
        assertThat(post(id, "payouts/retry", null, UUID.randomUUID()).status).isEqualTo(202);
        awaitStatus(id, "PAID_OUT");
        awaitCallback(orderId, "PAYOUT", "PAID_OUT");
        assertThat(FAKE.transfers).hasValue(2);
        assertThat(count("payouts WHERE payment_id = '" + id + "' AND status = 'PAID'")).isEqualTo(2);

        // Nothing left to send again.
        assertThat(post(id, "payouts/retry", null, UUID.randomUUID()).status).isEqualTo(409);
    }

    // --- trace context ----------------------------------------------------------------------------------------

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String CALLER_SPAN = "00f067aa0ba902b7";
    private static final String TRACEPARENT = "00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}";

    @Test
    void theCallersTraceFollowsTheProviderCallAndTheCallback() throws Exception {
        UUID orderId = UUID.randomUUID();
        createWithTraceparent(orderId, "00-" + TRACE_ID + "-" + CALLER_SPAN + "-01");
        awaitCallback(orderId, "PREAUTH", "AUTHORISED");

        // Same trace on every hop, each outgoing call with a span of its own.
        assertThat(FAKE.providerTraceparents).anySatisfy(header ->
                assertThat(header).matches("00-" + TRACE_ID + "-[0-9a-f]{16}-01").doesNotContain(CALLER_SPAN));
        assertThat(FAKE.callbackTraceparents.get(orderId.toString()))
                .matches("00-" + TRACE_ID + "-[0-9a-f]{16}-01").doesNotContain(CALLER_SPAN);
    }

    @Test
    void aMissingOrInvalidTraceparentStartsANewTrace() throws Exception {
        UUID withoutHeader = UUID.randomUUID();
        create(withoutHeader, 1000, "tok_ok", UUID.randomUUID());
        UUID invalidHeader = UUID.randomUUID();
        createWithTraceparent(invalidHeader, "00-" + "0".repeat(32) + "-" + CALLER_SPAN + "-01");

        awaitCallback(withoutHeader, "PREAUTH", "AUTHORISED");
        awaitCallback(invalidHeader, "PREAUTH", "AUTHORISED");

        String started = FAKE.callbackTraceparents.get(withoutHeader.toString());
        String replaced = FAKE.callbackTraceparents.get(invalidHeader.toString());
        assertThat(started).matches(TRACEPARENT);
        assertThat(replaced).matches(TRACEPARENT).doesNotContain("0".repeat(32));
        assertThat(started.substring(3, 35)).isNotEqualTo(replaced.substring(3, 35));
    }

    // --- access control ---------------------------------------------------------------------------------------

    @Test
    void internalEndpointsRequireAServiceToken() throws Exception {
        String path = "/internal/payments/" + UUID.randomUUID();

        Response anonymous = request("GET", path, null, null, null);
        assertThat(anonymous.status).isEqualTo(401);
        assertThat(anonymous.json.get("title").asText()).isEqualTo("Authentication required");

        assertThat(request("GET", path, null, null, token(List.of("client"), JWT_SECRET, ISSUER)).status).isEqualTo(403);
        assertThat(request("GET", path, null, null,
                token(List.of("service"), "another-secret-with-more-than-32-characters", ISSUER)).status).isEqualTo(401);
        assertThat(request("GET", path, null, null, token(List.of("service"), JWT_SECRET, "someone-else")).status).isEqualTo(401);
        assertThat(request("GET", path, null, null, serviceToken()).status).isEqualTo(404);
    }

    @Test
    void healthAndMetricsAreOnTheManagementPortOnly() throws Exception {
        assertThat(managementPort).isNotEqualTo(port);
        assertThat(statusOf(managementPort, "/actuator/health/readiness")).isEqualTo(200);
        assertThat(statusOf(managementPort, "/actuator/health/liveness")).isEqualTo(200);
        assertThat(statusOf(managementPort, "/actuator/prometheus")).isEqualTo(200);
        assertThat(statusOf(managementPort, "/actuator/env")).isEqualTo(401);

        // Names used by the Grafana dashboards and alert rules (guide, section 10).
        assertThat(bodyOf(managementPort, "/actuator/prometheus")).contains(
                "outbox_pending{service=\"payment\"}",
                "callback_dead_total{service=\"payment\"}",
                "resilience4j_circuitbreaker_state{name=\"provider\",service=\"payment\",state=\"open\"}",
                "resilience4j_bulkhead_available_concurrent_calls{name=\"provider\"");

        // The API port serves no actuator endpoint at all.
        assertThat(statusOf(port, "/actuator/health/readiness")).isEqualTo(404);
        assertThat(statusOf(port, "/actuator/prometheus")).isEqualTo(404);
    }

    @Test
    void callbacksOnlyGoToAllowedHosts() throws Exception {
        String body = createBody(UUID.randomUUID(), 1000, "tok_ok", "http://attacker.example/steal");

        Response response = request("POST", "/internal/payments", body, UUID.randomUUID(), serviceToken());

        assertThat(response.status).isEqualTo(400);
    }

    @Test
    void invalidRequestsAreDescribedField() throws Exception {
        Response response = request("POST", "/internal/payments", "{\"orderId\":\"" + UUID.randomUUID() + "\"}",
                UUID.randomUUID(), serviceToken());

        assertThat(response.status).isEqualTo(400);
        assertThat(response.json.get("errors").findValuesAsText("field")).contains("amount", "paymentToken", "callbackUrl");
    }

    @Test
    void anIdempotencyKeyIsRequired() throws Exception {
        String body = createBody(UUID.randomUUID(), 1000, "tok_ok", callbackUrl(UUID.randomUUID()));

        assertThat(request("POST", "/internal/payments", body, null, serviceToken()).status).isEqualTo(400);
    }

    // --- helpers ----------------------------------------------------------------------------------------------

    private record Response(int status, JsonNode json, String location, String body) {
    }

    private String authorised(UUID orderId) throws Exception {
        String id = create(orderId, 10000, "tok_ok", UUID.randomUUID()).json.get("id").asText();
        awaitStatus(id, "AUTHORISED");
        return id;
    }

    private String captured(UUID orderId, int amount) throws Exception {
        String id = create(orderId, amount, "tok_ok", UUID.randomUUID()).json.get("id").asText();
        awaitStatus(id, "AUTHORISED");
        post(id, "capture", null, UUID.randomUUID());
        awaitStatus(id, "CAPTURED");
        return id;
    }

    private Response create(UUID orderId, int amount, String token, UUID key) throws Exception {
        return request("POST", "/internal/payments", createBody(orderId, amount, token, callbackUrl(orderId)), key,
                serviceToken());
    }

    private Response createWithTraceparent(UUID orderId, String traceparent) throws Exception {
        String body = createBody(orderId, 1000, "tok_ok", callbackUrl(orderId));
        return send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/internal/payments"))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Authorization", "Bearer " + serviceToken())
                .header("traceparent", traceparent)
                .build());
    }

    private static String callbackUrl(UUID orderId) {
        return FAKE.url() + "/internal/orders/" + orderId + "/events";
    }

    private String createBody(UUID orderId, int amount, String token, String callbackUrl) throws Exception {
        return mapper.writeValueAsString(Map.of(
                "orderId", orderId,
                "amount", Map.of("amount", amount, "currency", "EUR"),
                "paymentToken", token,
                "callbackUrl", callbackUrl));
    }

    private Response post(String id, String action, String body, UUID key) throws Exception {
        return request("POST", "/internal/payments/" + id + "/" + action, body, key, serviceToken());
    }

    private Response get(String id) throws Exception {
        return request("GET", "/internal/payments/" + id, null, null, serviceToken());
    }

    private Response request(String method, String path, String body, UUID key, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json");
        if (key != null) {
            builder.header("Idempotency-Key", key.toString());
        }
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return send(builder.build());
    }

    private Response webhook(String body, String signature) throws Exception {
        return send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/webhooks/provider"))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json")
                .header("X-Provider-Signature", signature)
                .build());
    }

    /** Status of an unauthenticated GET; the body is ignored (Prometheus answers in plain text). */
    private int statusOf(int targetPort, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + targetPort + path)).GET().build();
        return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private String bodyOf(int targetPort, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + targetPort + path)).GET().build();
        return http.send(request, HttpResponse.BodyHandlers.ofString()).body();
    }

    private Response send(HttpRequest request) throws Exception {
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        String path = request.uri().getPath();
        // Every answer of the service is also a contract test against openapi/payment.yaml.
        if (path.startsWith("/internal/payments") || path.startsWith("/webhooks/")) {
            assertThat(Contract.check(request.method(), path, response)).as("contract deviations").isEmpty();
        }
        JsonNode json = response.body().isEmpty() ? null : mapper.readTree(response.body());
        return new Response(response.statusCode(), json, response.headers().firstValue("Location").orElse(null),
                response.body());
    }

    private void awaitStatus(String id, String status) {
        await().atMost(TIMEOUT).pollInterval(Duration.ofMillis(20)).until(() ->
                status.equals(get(id).json.get("status").asText()));
    }

    private JsonNode awaitCallback(UUID orderId, String step, String outcome) {
        return await().atMost(TIMEOUT).pollInterval(Duration.ofMillis(20)).until(() -> FAKE.callbacks.stream()
                .filter(event -> event.get("orderId").asText().equals(orderId.toString())
                        && event.get("step").asText().equals(step)
                        && event.get("outcome").asText().equals(outcome))
                .findFirst().orElse(null), java.util.Objects::nonNull);
    }

    private long count(String fromWhere) {
        return jdbc.sql("SELECT count(*) FROM " + fromWhere).query(Long.class).single();
    }

    private int outboxAttempts(UUID orderId) {
        return jdbc.sql("SELECT coalesce(max(attempts), 0) FROM outbox WHERE order_id = :id")
                .param("id", orderId).query(Integer.class).single();
    }

    private static <T> List<T> concurrently(int times, Callable<T> call) throws Exception {
        List<Callable<T>> calls = new ArrayList<>();
        for (int i = 0; i < times; i++) {
            calls.add(call);
        }
        return run(calls);
    }

    private static <T> List<T> run(List<Callable<T>> calls) throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<T> results = new ArrayList<>();
            for (Future<T> future : executor.invokeAll(calls)) {
                results.add(future.get());
            }
            return results;
        }
    }

    private static String serviceToken() throws Exception {
        return token(List.of("service"), JWT_SECRET, ISSUER);
    }

    private static String token(List<String> roles, String secret, String issuer) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .subject("order")
                .claim("roles", roles)
                .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                .build();
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        jwt.sign(new MACSigner(secret.getBytes(StandardCharsets.UTF_8)));
        return jwt.serialize();
    }

    private static String sign(String body, Instant at) throws Exception {
        long timestamp = at.getEpochSecond();
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8));
        return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(digest);
    }
}
