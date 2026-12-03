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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;

/**
 * The service against the real simulated provider (services/mock-provider), built from its Dockerfile, with the fault
 * modes of the guide (section 7.1). Order is still a stand-in that records the callbacks.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MockProviderTest {

    private static final String JWT_SECRET = "test-service-jwt-secret-at-least-32-characters";
    private static final String WEBHOOK_SECRET = "test-webhook-secret-at-least-32-characters";
    private static final Duration TIMEOUT = Duration.ofSeconds(40);

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17.6-alpine");
    private static final GenericContainer<?> PROVIDER = new GenericContainer<>(
            new ImageFromDockerfile("ubercastagne-mock-provider-test", true)
                    .withFileFromPath(".", Path.of("..", "mock-provider")))
            .withExposedPorts(8090)
            .withEnv("PROVIDER_WEBHOOK_SECRET", WEBHOOK_SECRET)
            .waitingFor(Wait.forHttp("/health").forPort(8090));
    private static final FakeHttp ORDER;

    static {
        POSTGRES.start();
        PROVIDER.start();
        try {
            ORDER = new FakeHttp();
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
        registry.add("payment.provider.base-url", MockProviderTest::providerUrl);
        // Short client timeout, so that a provider which never answers is detected quickly.
        registry.add("payment.provider.read-timeout", () -> "1s");
        registry.add("payment.callback.allowed-hosts", () -> "localhost");
        registry.add("payment.callback.poll-interval", () -> "PT0.05S");
        registry.add("payment.worker.poll-interval", () -> "PT0.05S");
        registry.add("payment.worker.max-backoff", () -> "1s");
    }

    @LocalServerPort
    private int port;

    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void reset() throws Exception {
        provider("POST", "/control/reset", null);
        ORDER.reset();
    }

    @AfterAll
    static void stop() {
        PROVIDER.stop();
        POSTGRES.stop();
    }

    /** ADR-07: the provider authorises the card but its answer is lost. The retry must not authorise again. */
    @Test
    void aLostAnswerDoesNotCreateASecondAuthorisation() throws Exception {
        provider("POST", "/control/faults", "{\"mode\":\"TIMEOUT_AFTER_SUCCESS\"}");
        UUID orderId = UUID.randomUUID();

        String id = create(orderId);
        awaitStatus(id, "AUTHORISED");
        awaitCallback(orderId, "PREAUTH", "AUTHORISED");

        JsonNode stats = provider("GET", "/control/stats", null);
        assertThat(stats.get("calls").asInt()).isGreaterThanOrEqualTo(2);
        assertThat(stats.get("authorisationsCreated").asInt()).isEqualTo(1);
    }

    /** RES-1, shortened: the provider is down for a few seconds, then comes back by itself. */
    @Test
    void aPaymentWaitsDuringAnOutageThenResumesWithOneAuthorisation() throws Exception {
        provider("POST", "/control/faults", "{\"mode\":\"ERROR_503\",\"durationSec\":5}");
        UUID orderId = UUID.randomUUID();

        String id = create(orderId);
        awaitStatus(id, "PENDING_PROVIDER");
        assertThat(awaitCallback(orderId, "PREAUTH", "PENDING").get("reasonCode").asText())
                .isEqualTo("PROVIDER_UNAVAILABLE");

        awaitStatus(id, "AUTHORISED");
        awaitCallback(orderId, "PREAUTH", "AUTHORISED");
        assertThat(provider("GET", "/control/faults", null).get("mode").asText()).isEqualTo("NONE");
        assertThat(provider("GET", "/control/stats", null).get("authorisationsCreated").asInt()).isEqualTo(1);
    }

    // --- helpers ----------------------------------------------------------------------------------------------

    private static String providerUrl() {
        return "http://" + PROVIDER.getHost() + ":" + PROVIDER.getMappedPort(8090);
    }

    private String create(UUID orderId) throws Exception {
        String body = mapper.writeValueAsString(Map.of(
                "orderId", orderId,
                "amount", Map.of("amount", 10000, "currency", "EUR"),
                "paymentToken", "tok_ok",
                "callbackUrl", ORDER.url() + "/internal/orders/" + orderId + "/events"));
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(service("/internal/payments"))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Authorization", "Bearer " + serviceToken())
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(202);
        return mapper.readTree(response.body()).get("id").asText();
    }

    private void awaitStatus(String id, String status) {
        await().atMost(TIMEOUT).pollInterval(Duration.ofMillis(50)).until(() -> {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(service("/internal/payments/" + id))
                    .header("Authorization", "Bearer " + serviceToken()).build(), HttpResponse.BodyHandlers.ofString());
            return status.equals(mapper.readTree(response.body()).get("status").asText());
        });
    }

    private JsonNode awaitCallback(UUID orderId, String step, String outcome) {
        return await().atMost(TIMEOUT).pollInterval(Duration.ofMillis(50)).until(() -> ORDER.callbacks.stream()
                .filter(event -> event.get("orderId").asText().equals(orderId.toString())
                        && event.get("step").asText().equals(step)
                        && event.get("outcome").asText().equals(outcome))
                .findFirst().orElse(null), Objects::nonNull);
    }

    private JsonNode provider(String method, String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(providerUrl() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json")
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(method + " " + path).isEqualTo(200);
        return mapper.readTree(response.body());
    }

    private URI service(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static String serviceToken() throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer("ubercastagne-internal")
                .subject("order")
                .claim("roles", List.of("service"))
                .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                .build();
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        jwt.sign(new MACSigner(JWT_SECRET.getBytes(StandardCharsets.UTF_8)));
        return jwt.serialize();
    }
}
