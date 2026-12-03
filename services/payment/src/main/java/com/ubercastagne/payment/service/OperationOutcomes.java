package com.ubercastagne.payment.service;

import com.ubercastagne.payment.common.Backoff;
import com.ubercastagne.payment.common.outbox.OutboxService;
import com.ubercastagne.payment.config.PaymentProperties;
import com.ubercastagne.payment.domain.Operation;
import com.ubercastagne.payment.domain.OperationType;
import com.ubercastagne.payment.domain.Payment;
import com.ubercastagne.payment.domain.PaymentStatus;
import com.ubercastagne.payment.persistence.OperationRepository;
import com.ubercastagne.payment.persistence.PaymentRepository;
import com.ubercastagne.payment.provider.ProviderResult;
import java.time.Duration;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies what the provider answered, in one transaction with the callback to Order (outbox). An operation that is no
 * longer pending is ignored: the worker and a webhook may report the same result.
 */
@Service
public class OperationOutcomes {

    private static final Logger log = LoggerFactory.getLogger(OperationOutcomes.class);
    private static final int PREAUTH_ATTEMPTS_BEFORE_PENDING = 3;
    private static final String PROVIDER_UNAVAILABLE = "PROVIDER_UNAVAILABLE";
    private static final String PROVIDER_UNAVAILABLE_REASON = "Payment provider unavailable, retrying automatically.";

    private final PaymentRepository payments;
    private final OperationRepository operations;
    private final OutboxService outbox;
    private final PaymentProperties properties;

    public OperationOutcomes(PaymentRepository payments, OperationRepository operations, OutboxService outbox,
            PaymentProperties properties) {
        this.payments = payments;
        this.operations = operations;
        this.outbox = outbox;
        this.properties = properties;
    }

    @Transactional
    public void apply(Operation claimed, ProviderResult result) {
        Payment payment = payments.lock(claimed.paymentId()).orElseThrow();
        Operation operation = operations.lock(claimed.id()).orElseThrow();
        if (!operation.isPending()) {
            return;
        }
        switch (result) {
            case ProviderResult.Pending pending -> operations.retryLater(operation.id(), properties.worker().maxBackoff());
            case ProviderResult.Done done -> {
                operations.finish(operation.id(), "DONE");
                succeeded(payment, operation, done);
            }
            case ProviderResult.Refused refused -> {
                log.warn("Provider refused {}: {}", operation.type(), refused.code());
                operations.finish(operation.id(), "FAILED");
                payments.recordError(payment.id(), refused.code() + ": " + refused.message());
                refused(payment, operation, refused);
            }
        }
    }

    /** The provider could not be reached, or its answer is unknown: retry with the same key. */
    @Transactional
    public void failed(Operation claimed, String error) {
        Payment payment = payments.lock(claimed.paymentId()).orElseThrow();
        Operation operation = operations.lock(claimed.id()).orElseThrow();
        if (!operation.isPending()) {
            return;
        }
        log.warn("{} attempt {} failed: {}", operation.type(), operation.attempts(), error);
        payments.countAttempt(payment.id());
        payments.recordError(payment.id(), error);
        operations.retryLater(operation.id(), Backoff.after(operation.attempts(), properties.worker().maxBackoff()));
        if (operation.attempts() >= PREAUTH_ATTEMPTS_BEFORE_PENDING) {
            markProviderPending(payment, operation);
        }
    }

    /** The call never left the service: the provider cannot hold anything because of this attempt. */
    @Transactional
    public void notAttempted(Operation claimed, Duration delay, boolean providerDown) {
        Payment payment = payments.lock(claimed.paymentId()).orElseThrow();
        Operation operation = operations.lock(claimed.id()).orElseThrow();
        if (!operation.isPending()) {
            return;
        }
        operations.retryLaterNotAttempted(operation.id(), delay);
        if (providerDown) {
            markProviderPending(payment, operation);
        }
    }

    private void markProviderPending(Payment payment, Operation operation) {
        if (operation.type() == OperationType.PREAUTH && payment.status() == PaymentStatus.REQUESTED) {
            payments.setStatus(payment.id(), PaymentStatus.PENDING_PROVIDER);
            notify(payment, operation, "PREAUTH", "PENDING", PROVIDER_UNAVAILABLE, PROVIDER_UNAVAILABLE_REASON);
        }
    }

    private void succeeded(Payment payment, Operation operation, ProviderResult.Done done) {
        switch (operation.type()) {
            case PREAUTH -> {
                payments.authorised(payment.id(), done.reference(), done.expiresAt());
                notify(payment, operation, "PREAUTH", "AUTHORISED", null, null);
            }
            case RENEW -> {
                payments.renewed(payment.id(), done.expiresAt());
                notify(payment, operation, "PREAUTH_RENEWAL", "AUTHORISED", null, null);
            }
            case REAUTHORISE -> {
                String replaced = payment.providerAuthorisationId();
                payments.authorised(payment.id(), done.reference(), done.expiresAt());
                notify(payment, operation, "PREAUTH_RENEWAL", "AUTHORISED", null, null);
                // Nothing must stay held on the old card.
                if (replaced != null && !replaced.equals(done.reference())) {
                    operations.enqueueVoid(payment.id(), UUID.randomUUID(), replaced, operation.correlation());
                }
            }
            case VOID -> log.info("Replaced authorisation {} cancelled", operation.providerReference());
            case CAPTURE -> {
                payments.setStatus(payment.id(), PaymentStatus.CAPTURED);
                notify(payment, operation, "CAPTURE", "CAPTURED", null, null);
            }
            case RELEASE -> released(payment, operation);
            case REFUND -> {
                payments.refunded(payment.id(), payment.amountCents());
                notify(payment, operation, "REFUND", "REFUNDED", null, null);
            }
            case PAYOUT -> {
                payments.payoutPaid(operation.payoutId(), done.reference());
                payoutProgress(payment, operation);
            }
        }
    }

    private void refused(Payment payment, Operation operation, ProviderResult.Refused refused) {
        switch (operation.type()) {
            case PREAUTH -> {
                payments.setStatus(payment.id(), PaymentStatus.REFUSED);
                notify(payment, operation, "PREAUTH", "REFUSED", refused.code(), "The card was refused.");
            }
            case RENEW -> notify(payment, operation, "PREAUTH_RENEWAL", "REFUSED", refused.code(),
                    "The card pre-authorisation could not be renewed.");
            // The payment keeps its current authorisation; the client may try another card.
            case REAUTHORISE -> notify(payment, operation, "PREAUTH_RENEWAL", "REFUSED", refused.code(),
                    "The new card was refused.");
            // Already cancelled or expired at the provider: nothing is held any more.
            case VOID -> log.info("Replaced authorisation {} no longer held: {}", operation.providerReference(),
                    refused.code());
            case CAPTURE -> notify(payment, operation, "CAPTURE", "REFUSED", refused.code(),
                    "The payment could not be charged.");
            // Nothing is held any more at the provider (already released or expired).
            case RELEASE -> released(payment, operation);
            case REFUND -> notify(payment, operation, "REFUND", "REFUSED", refused.code(),
                    "The refund was refused by the payment provider.");
            case PAYOUT -> {
                payments.payoutFailed(operation.payoutId());
                payoutProgress(payment, operation);
            }
        }
    }

    private void released(Payment payment, Operation operation) {
        if (payment.status() != PaymentStatus.REFUSED) {
            payments.setStatus(payment.id(), PaymentStatus.RELEASED);
        }
        notify(payment, operation, "RELEASE", "RELEASED", null, null);
    }

    /** Order hears about payouts once, when every share has reached a final state. */
    private void payoutProgress(Payment payment, Operation operation) {
        if (payments.payoutsWithStatus(payment.id(), "PENDING") > 0) {
            return;
        }
        if (payments.payoutsWithStatus(payment.id(), "FAILED") > 0) {
            notify(payment, operation, "PAYOUT", "FAILED", "PAYOUT_REFUSED",
                    "A payout was refused and needs an administrator.");
        } else {
            payments.setStatus(payment.id(), PaymentStatus.PAID_OUT);
            notify(payment, operation, "PAYOUT", "PAID_OUT", null, null);
        }
    }

    private void notify(Payment payment, Operation operation, String step, String outcome, String code, String reason) {
        outbox.enqueue(payment, step, outcome, code, reason, operation.correlation());
    }
}
