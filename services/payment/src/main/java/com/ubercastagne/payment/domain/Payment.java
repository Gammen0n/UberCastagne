package com.ubercastagne.payment.domain;

import java.time.Instant;
import java.util.UUID;

public record Payment(
        UUID id,
        UUID orderId,
        PaymentStatus status,
        int amountCents,
        String currency,
        String providerPaymentToken,
        String providerAuthorisationId,
        Instant authorisationExpiresAt,
        Instant captureAt,
        int refundedCents,
        int attempts,
        String callbackUrl) {
}
