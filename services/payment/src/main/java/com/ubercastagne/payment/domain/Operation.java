package com.ubercastagne.payment.domain;

import java.util.UUID;

/** One durable call to the provider. The same providerKey is sent on every attempt. */
public record Operation(
        long id,
        UUID paymentId,
        OperationType type,
        String status,
        UUID providerKey,
        UUID payoutId,
        int attempts,
        String correlationId) {

    public boolean isPending() {
        return "PENDING".equals(status);
    }
}
