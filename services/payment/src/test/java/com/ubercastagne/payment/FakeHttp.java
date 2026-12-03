package com.ubercastagne.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Provider and Order stand-ins, on real sockets, so the tests go through the real HTTP clients. */
final class FakeHttp {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String FAR_EXPIRY = "2099-01-01T00:00:00Z";

    final List<JsonNode> callbacks = new CopyOnWriteArrayList<>();
    final List<String> callbackAuthorizations = new CopyOnWriteArrayList<>();
    /** Last traceparent received on a callback, by order id. */
    final Map<String, String> callbackTraceparents = new ConcurrentHashMap<>();
    final List<String> providerTraceparents = new CopyOnWriteArrayList<>();
    final AtomicInteger callbackStatus = new AtomicInteger(204);
    final AtomicInteger providerCalls = new AtomicInteger();
    final AtomicInteger authorisationEffects = new AtomicInteger();
    final AtomicInteger transfers = new AtomicInteger();

    /** Forced answer for every provider call; 0 means normal behaviour. */
    final AtomicInteger providerStatus = new AtomicInteger();
    /** Expiry of the next authorisations: a near date makes the service renew them. */
    final AtomicReference<String> authorisationExpiresAt = new AtomicReference<>(FAR_EXPIRY);
    final AtomicBoolean refuseRenewals = new AtomicBoolean();
    final AtomicBoolean refuseTransfers = new AtomicBoolean();
    /** Authorisation ids received on /cancel. */
    final List<String> cancelledAuthorisations = new CopyOnWriteArrayList<>();
    private final Map<String, String> authorisationsByKey = new ConcurrentHashMap<>();
    private final HttpServer server;

    FakeHttp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/v1", this::provider);
        server.createContext("/internal/orders", this::callback);
        server.start();
    }

    String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    void reset() {
        callbacks.clear();
        callbackAuthorizations.clear();
        callbackTraceparents.clear();
        providerTraceparents.clear();
        callbackStatus.set(204);
        providerCalls.set(0);
        authorisationEffects.set(0);
        transfers.set(0);
        providerStatus.set(0);
        authorisationExpiresAt.set(FAR_EXPIRY);
        refuseRenewals.set(false);
        refuseTransfers.set(false);
        cancelledAuthorisations.clear();
        authorisationsByKey.clear();
    }

    private void provider(HttpExchange exchange) throws IOException {
        providerCalls.incrementAndGet();
        providerTraceparents.add(String.valueOf(exchange.getRequestHeaders().getFirst("traceparent")));
        JsonNode body = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
        String path = exchange.getRequestURI().getPath();
        String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");

        int forced = providerStatus.get();
        if (forced == 202) {
            respond(exchange, 202, "{\"status\":\"PENDING\"}");
        } else if (forced != 0) {
            respond(exchange, forced, "{\"code\":\"FORCED\",\"message\":\"Forced answer\"}");
        } else if (path.equals("/v1/authorisations")) {
            if ("tok_refused".equals(body.path("paymentToken").asText())) {
                respond(exchange, 402, "{\"code\":\"CARD_REFUSED\",\"message\":\"Refused\"}");
                return;
            }
            String id = authorisationsByKey.computeIfAbsent(key, k -> {
                authorisationEffects.incrementAndGet();
                return "auth_" + k;
            });
            respond(exchange, 201, "{\"id\":\"" + id + "\",\"expiresAt\":\"" + authorisationExpiresAt.get() + "\"}");
        } else if (path.equals("/v1/transfers")) {
            if (refuseTransfers.get()) {
                respond(exchange, 402, "{\"code\":\"TRANSFER_REFUSED\",\"message\":\"Refused\"}");
                return;
            }
            transfers.incrementAndGet();
            respond(exchange, 201, "{\"id\":\"tr_" + key + "\"}");
        } else if (path.endsWith("/renew") && refuseRenewals.get()) {
            respond(exchange, 402, "{\"code\":\"RENEWAL_REFUSED\",\"message\":\"Refused\"}");
        } else {
            if (path.endsWith("/cancel")) {
                cancelledAuthorisations.add(path.split("/")[3]);
            }
            respond(exchange, 200, "{\"id\":\"auth\",\"expiresAt\":\"2099-06-01T00:00:00Z\"}");
        }
    }

    private void callback(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        int status = callbackStatus.get();
        if (status == 204) {
            JsonNode event = MAPPER.readTree(body);
            callbackTraceparents.put(event.path("orderId").asText(),
                    String.valueOf(exchange.getRequestHeaders().getFirst("traceparent")));
            callbacks.add(event);
            callbackAuthorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
        }
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
