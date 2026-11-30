package com.ubercastagne.payment.domain;

import com.ubercastagne.payment.common.correlation.Correlation;
import java.util.UUID;

/** One durable call to the provider. The same providerKey is sent on every attempt. */
public record Operation(
        long id,
        UUID paymentId,
        OperationType type,
        String status,
        UUID providerKey,
        UUID payoutId,
        /** Authorisation a VOID cancels; null for the other types, which act on the payment's current one. */
        String providerReference,
        int attempts,
        Correlation correlation) {

    public boolean isPending() {
        return "PENDING".equals(status);
    }
}
