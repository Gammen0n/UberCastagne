package com.ubercastagne.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ubercastagne.payment.api.dto.Dtos;
import com.ubercastagne.payment.common.correlation.Correlation;
import com.ubercastagne.payment.common.error.ApiException;
import com.ubercastagne.payment.common.error.Problems;
import com.ubercastagne.payment.common.idempotency.IdempotencyService;
import com.ubercastagne.payment.common.idempotency.IdempotencyService.StoredResponse;
import com.ubercastagne.payment.common.outbox.OutboxService;
import com.ubercastagne.payment.config.PaymentProperties;
import com.ubercastagne.payment.domain.BeneficiaryType;
import com.ubercastagne.payment.domain.OperationType;
import com.ubercastagne.payment.domain.Payment;
import com.ubercastagne.payment.domain.PaymentStatus;
import com.ubercastagne.payment.persistence.OperationRepository;
import com.ubercastagne.payment.persistence.PaymentRepository;
import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * State changes requested by Order. Each one locks the payment row, checks the state and queues a provider operation:
 * the request is durable before any external call, and a late cancellation cannot overtake a capture (or the reverse).
 */
@Service
public class PaymentService {

    private static final List<OperationType> CAPTURE_OR_RELEASE = List.of(OperationType.CAPTURE, OperationType.RELEASE);
    private static final List<OperationType> REFUND_OR_PAYOUT = List.of(OperationType.REFUND, OperationType.PAYOUT);

    private final PaymentRepository payments;
    private final OperationRepository operations;
    private final IdempotencyService idempotency;
    private final OutboxService outbox;
    private final PaymentProperties properties;
    private final ObjectMapper mapper;

    public PaymentService(PaymentRepository payments, OperationRepository operations, IdempotencyService idempotency,
            OutboxService outbox, PaymentProperties properties, ObjectMapper mapper) {
        this.payments = payments;
        this.operations = operations;
        this.idempotency = idempotency;
        this.outbox = outbox;
        this.properties = properties;
        this.mapper = mapper;
    }

    @Transactional(readOnly = true)
    public Dtos.PaymentView get(UUID id) {
        return Dtos.PaymentView.of(payments.find(id).orElseThrow(Problems::notFound));
    }

    @Transactional(readOnly = true)
    public java.util.Optional<String> latestEvent(UUID paymentId, String step) {
        var payment = payments.find(paymentId).orElseThrow(Problems::notFound);
        return outbox.latest(payment.orderId(), step);
    }

    @Transactional
    public StoredResponse create(UUID key, Dtos.CreatePayment request) {
        return idempotency.execute(key, "create", json(request), () -> {
            requireAllowedCallback(request.callbackUrl());
            if (request.amount().amount() <= 0) {
                throw Problems.badRequest("invalid-amount", "Invalid amount", "The amount must be greater than zero.");
            }
            UUID id = UUID.randomUUID();
            boolean created = payments.insert(id, request.orderId(), request.amount().amount(),
                    request.amount().currency(), request.paymentToken(), request.captureAt(), request.callbackUrl());
            if (!created) {
                throw new ApiException(HttpStatus.CONFLICT, "payment-exists", "Payment already exists",
                        "This order already has a payment.");
            }
            // The caller's key is reused with the provider: a retry cannot create a second pre-authorisation.
            operations.enqueue(id, OperationType.PREAUTH, key, null, correlation());
            return accepted(id);
        });
    }

    @Transactional
    public StoredResponse capture(UUID key, UUID id) {
        return idempotency.execute(key, "capture", id.toString(), () -> {
            Payment payment = lock(id);
            if (payment.status() != PaymentStatus.AUTHORISED) {
                throw Problems.wrongState("Only an authorised payment can be captured (status: " + payment.status() + ").");
            }
            if (operations.hasActive(id, CAPTURE_OR_RELEASE)) {
                throw Problems.wrongState("A capture or a release is already in progress for this payment.");
            }
            operations.enqueue(id, OperationType.CAPTURE, key, null, correlation());
            return accepted(id);
        });
    }

    /** Compensation: safe to repeat, and accepted while the pre-authorisation is still unresolved. */
    @Transactional
    public StoredResponse release(UUID key, UUID id) {
        return idempotency.execute(key, "release", id.toString(), () -> {
            Payment payment = lock(id);
            if (operations.hasActive(id, List.of(OperationType.CAPTURE))) {
                throw Problems.wrongState("A capture is in progress: wait for its result, then refund if needed.");
            }
            if (operations.hasActive(id, List.of(OperationType.RELEASE))) {
                return accepted(id);
            }
            switch (payment.status()) {
                case RELEASED -> {
                    // Already done: the earlier callback remains the result.
                }
                case REFUSED -> outbox.enqueue(payment, "RELEASE", "RELEASED", null, null, correlation());
                case REQUESTED, PENDING_PROVIDER -> {
                    if (operations.cancelUnsentPreauth(id)) {
                        payments.setStatus(id, PaymentStatus.RELEASED);
                        outbox.enqueue(payment, "RELEASE", "RELEASED", null, null, correlation());
                    } else {
                        // The provider may have authorised: the release runs after the pre-authorisation resolves.
                        operations.enqueue(id, OperationType.RELEASE, key, null, correlation());
                    }
                }
                case AUTHORISED -> operations.enqueue(id, OperationType.RELEASE, key, null, correlation());
                default -> throw Problems.wrongState(
                        "This payment was already captured: use a refund (status: " + payment.status() + ").");
            }
            return accepted(id);
        });
    }

    @Transactional
    public StoredResponse refund(UUID key, UUID id) {
        return idempotency.execute(key, "refund", id.toString(), () -> {
            Payment payment = lock(id);
            if (payment.status() == PaymentStatus.REFUNDED || operations.hasActive(id, List.of(OperationType.REFUND))) {
                return accepted(id);
            }
            if (payment.status() != PaymentStatus.CAPTURED) {
                throw Problems.wrongState("Only a captured payment can be refunded (status: " + payment.status() + ").");
            }
            if (payments.hasPayouts(id)) {
                throw Problems.wrongState("Payouts were already started for this payment.");
            }
            operations.enqueue(id, OperationType.REFUND, key, null, correlation());
            return accepted(id);
        });
    }

    @Transactional
    public StoredResponse payouts(UUID key, UUID id, Dtos.Payouts request) {
        return idempotency.execute(key, "payouts:" + id, json(request), () -> {
            Payment payment = lock(id);
            if (payment.status() != PaymentStatus.CAPTURED) {
                throw Problems.wrongState("Payouts require a captured payment (status: " + payment.status() + ").");
            }
            if (payments.hasPayouts(id) || operations.hasActive(id, REFUND_OR_PAYOUT)) {
                throw Problems.wrongState("Payouts or a refund were already started for this payment.");
            }
            validateShares(request.shares(), payment);

            for (Dtos.Share share : request.shares()) {
                UUID payoutId = UUID.randomUUID();
                UUID payoutKey = UUID.randomUUID();
                int amount = share.amount().amount();
                payments.insertPayout(payoutId, id, share.beneficiaryType(), share.beneficiaryId(), amount, payoutKey,
                        amount == 0);
                if (amount > 0) {
                    operations.enqueue(id, OperationType.PAYOUT, payoutKey, payoutId, correlation());
                }
            }
            return accepted(id);
        });
    }

    /**
     * New card after a refused renewal (SAD section 2.4: the client has 24 h, Order enforces the deadline). The new
     * card is pre-authorised; on success the authorisation it replaces is cancelled.
     */
    @Transactional
    public StoredResponse replacePaymentMethod(UUID key, UUID id, Dtos.PaymentMethod request) {
        return idempotency.execute(key, "payment-method:" + id, json(request), () -> {
            Payment payment = lock(id);
            if (payment.status() != PaymentStatus.AUTHORISED || !operations.lastRenewalRefused(id)) {
                throw Problems.wrongState("A new card is only accepted after a refused renewal (status: "
                        + payment.status() + ").");
            }
            payments.replacePaymentToken(id, request.paymentToken());
            // The caller's key is reused with the provider, as for the first pre-authorisation.
            operations.enqueue(id, OperationType.REAUTHORISE, key, null, correlation());
            return accepted(id);
        });
    }

    /** Sends the refused payouts again. Each one gets a new key: a refusal had no effect at the provider. */
    @Transactional
    public StoredResponse retryPayouts(UUID key, UUID id) {
        return idempotency.execute(key, "payouts-retry", id.toString(), () -> {
            Payment payment = lock(id);
            List<UUID> failed = payments.failedPayouts(id);
            if (payment.status() != PaymentStatus.CAPTURED || failed.isEmpty()
                    || operations.hasActive(id, List.of(OperationType.PAYOUT))) {
                throw Problems.wrongState("There is no refused payout to send again (status: " + payment.status()
                        + ").");
            }
            for (UUID payoutId : failed) {
                UUID payoutKey = UUID.randomUUID();
                payments.retryPayout(payoutId, payoutKey);
                operations.enqueue(id, OperationType.PAYOUT, payoutKey, payoutId, correlation());
            }
            return accepted(id);
        });
    }

    /** BR-9: the shares add up to the captured amount. */
    private static void validateShares(List<Dtos.Share> shares, Payment payment) {
        long total = 0;
        Set<String> seen = new HashSet<>();
        for (Dtos.Share share : shares) {
            boolean platform = share.beneficiaryType() == BeneficiaryType.PLATFORM;
            if (platform != (share.beneficiaryId() == null)) {
                throw Problems.badRequest("invalid-shares", "Invalid shares",
                        "Every share needs a beneficiaryId, except the PLATFORM share which has none.");
            }
            if (!share.amount().currency().equals(payment.currency())) {
                throw Problems.badRequest("invalid-shares", "Invalid shares", "Shares must use the payment's currency.");
            }
            if (!seen.add(share.beneficiaryType() + ":" + share.beneficiaryId())) {
                throw Problems.badRequest("invalid-shares", "Invalid shares", "A beneficiary can only appear once.");
            }
            total += share.amount().amount();
        }
        if (total != payment.amountCents()) {
            throw Problems.badRequest("invalid-shares", "Invalid shares",
                    "The shares add up to " + total + " but " + payment.amountCents() + " was captured.");
        }
    }

    /** Callbacks carry a service token, so they only go to the hosts of known services. */
    private void requireAllowedCallback(String callbackUrl) {
        URI uri;
        try {
            uri = URI.create(callbackUrl);
        } catch (IllegalArgumentException e) {
            throw invalidCallback();
        }
        boolean http = "http".equals(uri.getScheme()) || "https".equals(uri.getScheme());
        if (!http || uri.getHost() == null || !properties.callback().allowedHosts().contains(uri.getHost())) {
            throw invalidCallback();
        }
    }

    private static ApiException invalidCallback() {
        return Problems.badRequest("invalid-callback-url", "Invalid callback URL",
                "callbackUrl must be an http(s) URL on an allowed service host.");
    }

    private Payment lock(UUID id) {
        return payments.lock(id).orElseThrow(Problems::notFound);
    }

    private StoredResponse accepted(UUID id) {
        return new StoredResponse(id, HttpStatus.ACCEPTED.value(),
                json(Dtos.PaymentView.of(payments.find(id).orElseThrow(Problems::notFound))));
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialise " + value.getClass().getSimpleName(), e);
        }
    }

    private static Correlation correlation() {
        return Correlation.current();
    }
}
