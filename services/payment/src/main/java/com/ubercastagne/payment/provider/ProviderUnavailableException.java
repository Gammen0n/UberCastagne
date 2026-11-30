package com.ubercastagne.payment.provider;

/** Timeout, connection error, 429 or 5xx: the operation may or may not have happened. Counted by the circuit breaker. */
public class ProviderUnavailableException extends RuntimeException {

    public ProviderUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }

    public ProviderUnavailableException(String message) {
        super(message);
    }
}
