package com.ubercastagne.order;

import com.ubercastagne.security.CastagneSecurity;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static com.ubercastagne.order.OrderModels.*;
import static com.ubercastagne.security.ApiSupport.badRequest;

@RestController
class OrderController {
    private final OrderService orders;
    private final OrderStore store;
    private final OrderWorkflow workflow;
    private final OrderProperties config;

    OrderController(OrderService orders, OrderStore store, OrderWorkflow workflow, OrderProperties config) {
        this.orders = orders;
        this.store = store;
        this.workflow = workflow;
        this.config = config;
    }

    @PostMapping("/api/v1/orders/quote")
    Quote quote(Authentication authentication, @RequestBody Selection request) {
        requireRole(authentication, config.clientRole());
        return orders.quote(request);
    }

    @PostMapping("/api/v1/orders")
    ResponseEntity<Accepted> create(Authentication authentication, @RequestHeader("Idempotency-Key") UUID key,
                                    @RequestHeader(name = "X-Correlation-Id", required = false) String correlation,
                                    @RequestBody Creation request) {
        requireRole(authentication, config.clientRole());
        if (!Boolean.TRUE.equals(jwt(authentication).getClaim("age_verified"))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Verified age is required to place an order.");
        }
        String id = correlation != null && correlation.matches("[A-Za-z0-9._-]{1,128}")
                ? correlation : UUID.randomUUID().toString();
        return accepted(orders.create(authentication.getName(), key, request, id));
    }

    @GetMapping("/api/v1/orders")
    Page list(Authentication authentication, @RequestParam(defaultValue = "20") int limit,
              @RequestParam(required = false) String cursor) {
        if (limit < 1 || limit > 100) throw badRequest("Limit must be between 1 and 100.");
        Cursor previous = cursor == null || cursor.isBlank()
                ? new Cursor(OffsetDateTime.parse("9999-12-31T23:59:59Z"), new UUID(-1L, -1L)) : Cursor.parse(cursor);
        List<Summary> rows = store.list(authentication.getName(), previous.time(), previous.id(), limit + 1);
        boolean more = rows.size() > limit;
        if (!more) return new Page(rows, null);
        UUID last = rows.get(limit - 1).id();
        return new Page(rows.subList(0, limit), new Cursor(store.createdAt(last), last).encode());
    }

    @GetMapping("/api/v1/orders/{id}")
    Detail get(Authentication authentication, @PathVariable UUID id) {
        return orders.detail(authentication.getName(), id, hasRole(authentication, config.refereeRole()));
    }

    @PostMapping("/api/v1/orders/{id}/cancel")
    ResponseEntity<Accepted> cancel(Authentication authentication, @PathVariable UUID id,
                                    @RequestHeader("Idempotency-Key") UUID key) {
        return accepted(orders.cancel(authentication.getName(), id, key));
    }

    @PostMapping("/api/v1/orders/{id}/platform-cancel")
    ResponseEntity<Accepted> platformCancel(Authentication authentication, @PathVariable UUID id,
                                            @RequestHeader("Idempotency-Key") UUID key, @RequestBody Cancellation body) {
        requireRole(authentication, config.adminRole());
        return accepted(orders.platformCancel(authentication.getName(), id, key, body.reason()));
    }

    @PostMapping("/api/v1/orders/{id}/result")
    ResponseEntity<Accepted> result(Authentication authentication, @PathVariable UUID id,
                                    @RequestHeader("Idempotency-Key") UUID key, @RequestBody Result result) {
        requireRole(authentication, config.refereeRole());
        return accepted(orders.result(authentication.getName(), id, key, result));
    }

    @PostMapping("/internal/orders/{id}/events")
    ResponseEntity<Void> event(Authentication authentication, @PathVariable UUID id, @RequestBody Event event) {
        if (event.step() == null) throw badRequest("Callback step is required.");
        CastagneSecurity.requireService(jwt(authentication), OrderWorkflow.caller(event.step()));
        workflow.receive(id, event);
        return ResponseEntity.noContent().build();
    }

    private static Jwt jwt(Authentication authentication) {
        return (Jwt) authentication.getPrincipal();
    }

    private static boolean hasRole(Authentication authentication, String role) {
        return authentication.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_" + role));
    }

    private static void requireRole(Authentication authentication, String role) {
        if (!hasRole(authentication, role)) throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                "The caller does not have permission for this action.");
    }

    private static ResponseEntity<Accepted> accepted(Accepted result) {
        return ResponseEntity.accepted().location(URI.create("/api/v1/orders/" + result.id())).body(result);
    }

    record Cancellation(String reason) {}
    record Page(List<Summary> items, String nextCursor) {}

    private record Cursor(OffsetDateTime time, UUID id) {
        static Cursor parse(String encoded) {
            try {
                String[] fields = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8).split(",", -1);
                if (fields.length == 2) return new Cursor(OffsetDateTime.parse(fields[0]), UUID.fromString(fields[1]));
            } catch (IllegalArgumentException | DateTimeParseException ignored) {
                // Invalid cursor input is a client error.
            }
            throw badRequest("Invalid orders cursor.");
        }

        String encode() {
            return Base64.getUrlEncoder().withoutPadding().encodeToString((time + "," + id).getBytes(StandardCharsets.UTF_8));
        }
    }
}
