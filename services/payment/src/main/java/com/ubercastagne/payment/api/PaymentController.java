package com.ubercastagne.payment.api;

import com.ubercastagne.payment.api.dto.Dtos;
import com.ubercastagne.payment.common.idempotency.IdempotencyService.StoredResponse;
import com.ubercastagne.payment.service.PaymentService;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = "/internal/payments", produces = MediaType.APPLICATION_JSON_VALUE)
public class PaymentController {

    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    private final PaymentService payments;

    public PaymentController(PaymentService payments) {
        this.payments = payments;
    }

    @PostMapping
    ResponseEntity<String> create(@RequestHeader(IDEMPOTENCY_KEY) UUID key,
            @Valid @RequestBody Dtos.CreatePayment request) {
        return respond(payments.create(key, request));
    }

    @GetMapping("/{id}")
    Dtos.PaymentView get(@PathVariable UUID id) {
        return payments.get(id);
    }

    @GetMapping("/{id}/events/{step}/latest")
    ResponseEntity<String> latestEvent(@PathVariable UUID id, @PathVariable String step) {
        return payments.latestEvent(id, step).map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping("/{id}/capture")
    ResponseEntity<String> capture(@PathVariable UUID id, @RequestHeader(IDEMPOTENCY_KEY) UUID key) {
        return respond(payments.capture(key, id));
    }

    @PostMapping("/{id}/release")
    ResponseEntity<String> release(@PathVariable UUID id, @RequestHeader(IDEMPOTENCY_KEY) UUID key) {
        return respond(payments.release(key, id));
    }

    @PostMapping("/{id}/refund")
    ResponseEntity<String> refund(@PathVariable UUID id, @RequestHeader(IDEMPOTENCY_KEY) UUID key) {
        return respond(payments.refund(key, id));
    }

    @PostMapping("/{id}/payouts")
    ResponseEntity<String> payouts(@PathVariable UUID id, @RequestHeader(IDEMPOTENCY_KEY) UUID key,
            @Valid @RequestBody Dtos.Payouts request) {
        return respond(payments.payouts(key, id, request));
    }

    @PostMapping("/{id}/payouts/retry")
    ResponseEntity<String> retryPayouts(@PathVariable UUID id, @RequestHeader(IDEMPOTENCY_KEY) UUID key) {
        return respond(payments.retryPayouts(key, id));
    }

    @PostMapping("/{id}/payment-method")
    ResponseEntity<String> replacePaymentMethod(@PathVariable UUID id, @RequestHeader(IDEMPOTENCY_KEY) UUID key,
            @Valid @RequestBody Dtos.PaymentMethod request) {
        return respond(payments.replacePaymentMethod(key, id, request));
    }

    private static ResponseEntity<String> respond(StoredResponse stored) {
        HttpHeaders headers = new HttpHeaders();
        headers.setLocation(URI.create("/internal/payments/" + stored.paymentId()));
        return ResponseEntity.status(stored.status()).headers(headers).body(stored.body());
    }
}
