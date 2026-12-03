package com.ubercastagne.payment.job;

import com.ubercastagne.payment.config.PaymentProperties;
import com.ubercastagne.payment.domain.Operation;
import com.ubercastagne.payment.domain.OperationType;
import com.ubercastagne.payment.domain.Payment;
import com.ubercastagne.payment.persistence.OperationRepository;
import com.ubercastagne.payment.persistence.PaymentRepository;
import com.ubercastagne.payment.provider.ProviderClient;
import com.ubercastagne.payment.provider.ProviderResult;
import com.ubercastagne.payment.provider.ProviderUnavailableException;
import com.ubercastagne.payment.service.OperationOutcomes;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs queued provider operations. Calls happen outside any database transaction; a crash during a call only leaves a
 * lease that expires, and the operation runs again with the same idempotency key.
 */
@Component
public class OperationWorker {

    private static final Logger log = LoggerFactory.getLogger(OperationWorker.class);
    private static final Duration BULKHEAD_RETRY = Duration.ofSeconds(1);
    private static final Duration HALF_OPEN_RETRY = Duration.ofSeconds(1);
    private static final String PROVIDER = "provider";

    private final OperationRepository operations;
    private final PaymentRepository payments;
    private final OperationOutcomes outcomes;
    private final ProviderClient provider;
    private final PaymentProperties properties;
    private final CircuitBreaker circuitBreaker;
    private final Bulkhead bulkhead;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    /** When the circuit breaker last opened: operations blocked by it wait until it may let calls through again. */
    private volatile Instant breakerOpenedAt = Instant.EPOCH;

    public OperationWorker(OperationRepository operations, PaymentRepository payments, OperationOutcomes outcomes,
            ProviderClient provider, PaymentProperties properties, CircuitBreakerRegistry breakers,
            BulkheadRegistry bulkheads) {
        this.operations = operations;
        this.payments = payments;
        this.outcomes = outcomes;
        this.provider = provider;
        this.properties = properties;
        this.circuitBreaker = breakers.circuitBreaker(PROVIDER);
        this.bulkhead = bulkheads.bulkhead(PROVIDER);
        circuitBreaker.getEventPublisher().onStateTransition(event -> {
            if (event.getStateTransition().getToState() == CircuitBreaker.State.OPEN) {
                breakerOpenedAt = Instant.now();
            }
        });
    }

    @Scheduled(fixedDelayString = "${payment.worker.poll-interval}")
    void poll() {
        int capacity = bulkhead.getMetrics().getAvailableConcurrentCalls();
        if (capacity == 0) {
            return;
        }
        for (Operation operation : operations.claimDue(capacity, properties.worker().lease())) {
            executor.submit(() -> run(operation));
        }
    }

    private void run(Operation operation) {
        Payment payment = payments.find(operation.paymentId()).orElseThrow();
        // A scheduled renewal has no request behind it: it gets identifiers of its own.
        operation.correlation().orNew().applyToLogs();
        MDC.put("orderId", payment.orderId().toString());
        try {
            outcomes.apply(operation, call(operation, payment));
        } catch (CallNotPermittedException e) {
            outcomes.notAttempted(operation, untilBreakerMayAllowCalls(), true);
        } catch (BulkheadFullException e) {
            outcomes.notAttempted(operation, BULKHEAD_RETRY, false);
        } catch (ProviderUnavailableException e) {
            outcomes.failed(operation, e.getMessage());
        } catch (RuntimeException e) {
            // The lease expires and the operation is retried.
            log.error("Operation {} failed unexpectedly", operation.id(), e);
        } finally {
            MDC.clear();
        }
    }

    /**
     * Delay for an operation the open circuit breaker refused. It waits until the breaker may let calls through again
     * (end of the open period, plus up to 1 s so they do not all come back at once), not a fixed backoff: when the
     * provider is back, the whole backlog is due at once and drains at full speed (RES-1, experiment E3). In the
     * half-open state, while trial calls decide, it waits 1 s.
     */
    private Duration untilBreakerMayAllowCalls() {
        long openMillis = circuitBreaker.getCircuitBreakerConfig().getWaitIntervalFunctionInOpenState().apply(1);
        return delayForRefusedCall(circuitBreaker.getState(), breakerOpenedAt, Duration.ofMillis(openMillis),
                Instant.now(), Duration.ofMillis(ThreadLocalRandom.current().nextLong(1000)));
    }

    /** Pure part of {@link #untilBreakerMayAllowCalls()}: no clock, no randomness, so it can be unit tested. */
    static Duration delayForRefusedCall(CircuitBreaker.State state, Instant openedAt, Duration openWait, Instant now,
            Duration spread) {
        if (state != CircuitBreaker.State.OPEN) {
            return HALF_OPEN_RETRY.plus(spread);
        }
        Duration remaining = Duration.between(now, openedAt.plus(openWait));
        return (remaining.isNegative() ? Duration.ZERO : remaining).plus(spread);
    }

    private ProviderResult call(Operation operation, Payment payment) {
        // A release with no authorisation has nothing to undo at the provider (the pre-authorisation was refused).
        if (operation.type() == OperationType.RELEASE && payment.providerAuthorisationId() == null) {
            return new ProviderResult.Done(null, null);
        }
        Supplier<ProviderResult> call = () -> switch (operation.type()) {
            // The payment holds the new card's token: REAUTHORISE is a pre-authorisation on it.
            case PREAUTH, REAUTHORISE -> provider.authorise(payment, operation.providerKey());
            case VOID -> provider.cancel(operation.providerReference(), operation.providerKey());
            case RENEW -> provider.renew(payment, operation.providerKey());
            case CAPTURE -> provider.capture(payment, operation.providerKey());
            case RELEASE -> provider.release(payment, operation.providerKey());
            case REFUND -> provider.refund(payment, operation.providerKey());
            case PAYOUT -> provider.transfer(payment, payments.payout(operation.payoutId()), operation.providerKey());
        };
        return Bulkhead.decorateSupplier(bulkhead, CircuitBreaker.decorateSupplier(circuitBreaker, call)).get();
    }

    @PreDestroy
    void stop() {
        executor.shutdown();
    }
}
