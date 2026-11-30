package com.ubercastagne.payment.provider;

import java.time.Instant;

/** A definite answer from the provider. Anything uncertain is a ProviderUnavailableException instead. */
public sealed interface ProviderResult {

    /** @param reference the provider's id for the authorisation or transfer */
    record Done(String reference, Instant expiresAt) implements ProviderResult {
    }

    record Refused(String code, String message) implements ProviderResult {
    }

    /** Accepted by the provider; the result will come by webhook, or from the next attempt. */
    record Pending() implements ProviderResult {
    }
}
