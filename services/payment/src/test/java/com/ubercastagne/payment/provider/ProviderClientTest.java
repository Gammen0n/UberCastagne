package com.ubercastagne.payment.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.ubercastagne.payment.common.correlation.Correlation;
import com.ubercastagne.payment.common.correlation.TraceParent;
import com.ubercastagne.payment.config.PaymentProperties;
import com.ubercastagne.payment.domain.BeneficiaryType;
import com.ubercastagne.payment.domain.Payment;
import com.ubercastagne.payment.domain.PaymentStatus;
import com.ubercastagne.payment.domain.Payout;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

/**
 * How each provider answer is understood: a definite result, a refusal, or "unknown" (retry with the same key). A wrong
 * reading here means either a double charge or a payment stuck for nothing.
 */
class ProviderClientTest {

    private static final Duration READ_TIMEOUT = Duration.ofMillis(400);
    private static final UUID KEY = UUID.randomUUID();

    private record Answer(int status, String body, long delayMs) {
    }

    private record Received(String method, String path, Map<String, String> headers, String body) {
    }

    private final AtomicReference<Answer> answer = new AtomicReference<>(new Answer(200, "{}", 0));
    private final AtomicReference<Received> received = new AtomicReference<>();
    private HttpServer server;
    private ProviderClient client;
    private final ObjectMapper mapper = new ObjectMapper();

    private final Payment payment = new Payment(UUID.randomUUID(), UUID.randomUUID(), PaymentStatus.AUTHORISED, 12_000,
            "EUR", "tok_ok", "auth_42", null, null, 0, 0, "http://order/x");

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            received.set(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getPath(), Map.of(
                    "Idempotency-Key", String.valueOf(exchange.getRequestHeaders().getFirst("Idempotency-Key")),
                    "traceparent", String.valueOf(exchange.getRequestHeaders().getFirst("traceparent")),
                    "X-Correlation-Id", String.valueOf(exchange.getRequestHeaders().getFirst("X-Correlation-Id"))),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            Answer current = answer.get();
            try {
                Thread.sleep(current.delayMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] bytes = current.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(current.status(), bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                exchange.getResponseBody().write(bytes);
            }
            exchange.close();
        });
        server.start();
        client = new ProviderClient(properties("http://localhost:" + server.getAddress().getPort()), mapper);
    }

    @AfterEach
    void stop() {
        server.stop(0);
        MDC.clear();
    }

    private static PaymentProperties properties(String baseUrl) {
        return new PaymentProperties(
                new PaymentProperties.Security("x".repeat(32), "issuer"),
                new PaymentProperties.Provider(baseUrl, "y".repeat(32), Duration.ofMinutes(5), Duration.ofMillis(300),
                        READ_TIMEOUT),
                new PaymentProperties.Callback(Set.of("order"), Duration.ofSeconds(2), 12, Duration.ofMinutes(5),
                        Duration.ofMillis(500), 50),
                new PaymentProperties.Worker(Duration.ofMillis(100), Duration.ofSeconds(30), Duration.ofSeconds(30),
                        Duration.ofHours(24), Duration.ofMinutes(1)));
    }

    private void answer(int status, String body) {
        answer.set(new Answer(status, body, 0));
    }

    @Test
    void anAuthorisationIsADefiniteResultWithItsReferenceAndExpiry() {
        answer(201, "{\"id\":\"auth_1\",\"status\":\"AUTHORISED\",\"expiresAt\":\"2026-12-10T00:00:00Z\"}");

        ProviderResult result = client.authorise(payment, KEY);

        assertThat(result).isEqualTo(new ProviderResult.Done("auth_1", Instant.parse("2026-12-10T00:00:00Z")));
        assertThat(received.get().path()).isEqualTo("/v1/authorisations");
        assertThat(received.get().body()).contains("\"amount\":12000", "\"paymentToken\":\"tok_ok\"");
    }

    @Test
    void accepted202MeansTheResultComesLater() {
        answer(202, "{\"status\":\"PENDING\"}");

        assertThat(client.authorise(payment, KEY)).isEqualTo(new ProviderResult.Pending());
    }

    @Test
    void aClientErrorIsADefiniteRefusalWithTheProvidersReason() {
        answer(402, "{\"code\":\"CARD_REFUSED\",\"message\":\"The card was refused.\"}");

        assertThat(client.authorise(payment, KEY))
                .isEqualTo(new ProviderResult.Refused("CARD_REFUSED", "The card was refused."));
    }

    @Test
    void aRefusalWithoutDetailsGetsAGenericCode() {
        answer(409, "{}");

        assertThat(client.capture(payment, KEY)).isEqualTo(new ProviderResult.Refused("PROVIDER_REFUSED",
                "Refused by the provider"));
    }

    @Test
    void serverErrorsAndThrottlingMeanTheResultIsUnknown() {
        for (int status : new int[] {500, 502, 503, 429}) {
            answer(status, "{\"code\":\"UNAVAILABLE\"}");
            assertThatThrownBy(() -> client.authorise(payment, KEY)).as("status " + status)
                    .isInstanceOf(ProviderUnavailableException.class);
        }
    }

    @Test
    void anUnreadableAnswerIsUnknownNotARefusal() {
        answer(400, "<html>proxy error</html>");

        assertThatThrownBy(() -> client.authorise(payment, KEY)).isInstanceOf(ProviderUnavailableException.class);
    }

    @Test
    void aProviderSlowerThanTheReadTimeoutIsUnknown() {
        answer.set(new Answer(201, "{\"id\":\"auth_1\"}", READ_TIMEOUT.toMillis() + 400));

        assertThatThrownBy(() -> client.authorise(payment, KEY)).isInstanceOf(ProviderUnavailableException.class);
    }

    @Test
    void anUnreachableProviderIsUnknown() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        ProviderClient unreachable = new ProviderClient(properties("http://localhost:" + closedPort), mapper);

        assertThatThrownBy(() -> unreachable.authorise(payment, KEY)).isInstanceOf(ProviderUnavailableException.class);
    }

    @Test
    void everyCallCarriesTheIdempotencyKeyAndTheCorrelation() {
        String traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        new Correlation("corr-1", traceparent).applyToLogs();
        answer(200, "{\"id\":\"auth_42\"}");

        client.capture(payment, KEY);

        Map<String, String> headers = received.get().headers();
        assertThat(headers.get("Idempotency-Key")).isEqualTo(KEY.toString());
        assertThat(headers.get("X-Correlation-Id")).isEqualTo("corr-1");
        assertThat(TraceParent.traceId(headers.get("traceparent"))).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
        assertThat(headers.get("traceparent")).isNotEqualTo(traceparent);
    }

    @Test
    void operationsOnAnAuthorisationUseItsReference() {
        answer(200, "{\"id\":\"auth_42\"}");

        client.capture(payment, KEY);
        assertThat(received.get().path()).isEqualTo("/v1/authorisations/auth_42/capture");
        client.release(payment, KEY);
        assertThat(received.get().path()).isEqualTo("/v1/authorisations/auth_42/cancel");
        client.refund(payment, KEY);
        assertThat(received.get().path()).isEqualTo("/v1/authorisations/auth_42/refund");
        client.renew(payment, KEY);
        assertThat(received.get().path()).isEqualTo("/v1/authorisations/auth_42/renew");
        client.cancel("auth_replaced", KEY);
        assertThat(received.get().path()).isEqualTo("/v1/authorisations/auth_replaced/cancel");
    }

    @Test
    void aTransferNamesTheBeneficiaryAndTheAmount() {
        answer(201, "{\"id\":\"tr_1\",\"status\":\"PAID\"}");
        UUID fighter = UUID.randomUUID();

        ProviderResult result = client.transfer(payment,
                new Payout(UUID.randomUUID(), payment.id(), BeneficiaryType.FIGHTER, fighter, 7_000), KEY);

        assertThat(result).isEqualTo(new ProviderResult.Done("tr_1", null));
        assertThat(received.get().path()).isEqualTo("/v1/transfers");
        assertThat(received.get().body()).contains("\"amount\":7000", "\"beneficiaryType\":\"FIGHTER\"",
                fighter.toString());
    }
}
