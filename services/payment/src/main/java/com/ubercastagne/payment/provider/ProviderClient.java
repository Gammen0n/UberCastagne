package com.ubercastagne.payment.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ubercastagne.payment.common.correlation.Correlation;
import com.ubercastagne.payment.common.correlation.CorrelationFilter;
import com.ubercastagne.payment.common.correlation.TraceParent;
import com.ubercastagne.payment.config.PaymentProperties;
import com.ubercastagne.payment.domain.Payment;
import com.ubercastagne.payment.domain.Payout;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/** HTTP adapter to the payment provider. Its contract is described in services/mock-provider/README.md. */
@Component
public class ProviderClient {

    private final RestClient client;
    private final ObjectMapper mapper;

    public ProviderClient(PaymentProperties properties, ObjectMapper mapper) {
        this.mapper = mapper;
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(properties.provider().connectTimeout())
                .build());
        factory.setReadTimeout(properties.provider().readTimeout());
        this.client = RestClient.builder()
                .baseUrl(properties.provider().baseUrl())
                .requestFactory(factory)
                .build();
    }

    public ProviderResult authorise(Payment payment, UUID key) {
        return post("/v1/authorisations", key, Map.of(
                "amount", payment.amountCents(),
                "currency", payment.currency(),
                "paymentToken", payment.providerPaymentToken(),
                "reference", payment.id().toString()));
    }

    public ProviderResult renew(Payment payment, UUID key) {
        return post(authorisationPath(payment, "renew"), key, Map.of());
    }

    public ProviderResult capture(Payment payment, UUID key) {
        return post(authorisationPath(payment, "capture"), key, Map.of("amount", payment.amountCents()));
    }

    public ProviderResult release(Payment payment, UUID key) {
        return post(authorisationPath(payment, "cancel"), key, Map.of());
    }

    /** Cancels a given authorisation, for one that is no longer the payment's current one (replaced card). */
    public ProviderResult cancel(String authorisationId, UUID key) {
        return post("/v1/authorisations/" + authorisationId + "/cancel", key, Map.of());
    }

    public ProviderResult refund(Payment payment, UUID key) {
        return post(authorisationPath(payment, "refund"), key, Map.of("amount", payment.amountCents()));
    }

    public ProviderResult transfer(Payment payment, Payout payout, UUID key) {
        Map<String, Object> body = new HashMap<>();
        body.put("amount", payout.amountCents());
        body.put("currency", payment.currency());
        body.put("beneficiaryType", payout.beneficiaryType().name());
        body.put("beneficiaryId", payout.beneficiaryId());
        body.put("reference", payment.id().toString());
        return post("/v1/transfers", key, body);
    }

    private static String authorisationPath(Payment payment, String action) {
        return "/v1/authorisations/" + payment.providerAuthorisationId() + "/" + action;
    }

    private ProviderResult post(String path, UUID key, Object body) {
        try {
            Correlation correlation = Correlation.current();
            RestClient.RequestBodySpec request = client.post().uri(path)
                    .header("Idempotency-Key", key.toString())
                    .header(TraceParent.HEADER, TraceParent.child(correlation.traceparent()))
                    .contentType(MediaType.APPLICATION_JSON);
            if (correlation.id() != null) {
                request = request.header(CorrelationFilter.HEADER, correlation.id());
            }
            return request.body(body).exchange((req, response) -> {
                int status = response.getStatusCode().value();
                byte[] content = response.getBody().readAllBytes();
                return interpret(status, content);
            });
        } catch (RestClientException e) {
            throw new ProviderUnavailableException("Provider call failed: " + e.getMessage(), e);
        }
    }

    private ProviderResult interpret(int status, byte[] content) {
        if (status == 202) {
            return new ProviderResult.Pending();
        }
        if (status == 429 || status >= 500) {
            throw new ProviderUnavailableException("Provider answered " + status);
        }
        JsonNode json = parse(content, status);
        if (status >= 400) {
            return new ProviderResult.Refused(json.path("code").asText("PROVIDER_REFUSED"),
                    json.path("message").asText("Refused by the provider"));
        }
        String expiresAt = json.path("expiresAt").asText(null);
        return new ProviderResult.Done(json.path("id").asText(null), expiresAt == null ? null : Instant.parse(expiresAt));
    }

    private JsonNode parse(byte[] content, int status) {
        try {
            return mapper.readTree(content);
        } catch (IOException e) {
            throw new ProviderUnavailableException("Provider answered " + status + " with an unreadable body", e);
        }
    }
}
