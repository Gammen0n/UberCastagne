package com.ubercastagne.payment.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.ubercastagne.payment.common.correlation.Correlation;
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
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** What each provider answer does to the payment, and which callback Order receives. */
class OperationOutcomesTest {

    private static final UUID PAYMENT = UUID.randomUUID();
    private static final UUID PAYOUT = UUID.randomUUID();
    private static final Instant EXPIRES = Instant.parse("2026-12-10T00:00:00Z");

    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final OperationRepository operations = mock(OperationRepository.class);
    private final OutboxService outbox = mock(OutboxService.class);
    private OperationOutcomes outcomes;

    @BeforeEach
    void setUp() {
        PaymentProperties properties = new PaymentProperties(
                new PaymentProperties.Security("x".repeat(32), "issuer"),
                new PaymentProperties.Provider("http://provider", "y".repeat(32), Duration.ofMinutes(5),
                        Duration.ofMillis(500), Duration.ofSeconds(3)),
                new PaymentProperties.Callback(Set.of("order"), Duration.ofSeconds(2), 12, Duration.ofMinutes(5),
                        Duration.ofMillis(500), 50),
                new PaymentProperties.Worker(Duration.ofMillis(100), Duration.ofSeconds(30), Duration.ofSeconds(30),
                        Duration.ofHours(24), Duration.ofMinutes(1)));
        outcomes = new OperationOutcomes(payments, operations, outbox, properties);
    }

    private Payment payment(PaymentStatus status) {
        Payment payment = new Payment(PAYMENT, UUID.randomUUID(), status, 10_000, "EUR", "tok_ok", "auth_old", EXPIRES,
                null, 0, 0, "http://order/x");
        when(payments.lock(PAYMENT)).thenReturn(Optional.of(payment));
        return payment;
    }

    private Operation operation(OperationType type, String status, int attempts) {
        UUID payout = type == OperationType.PAYOUT ? PAYOUT : null;
        String reference = type == OperationType.VOID ? "auth_old" : null;
        Operation operation = new Operation(7L, PAYMENT, type, status, UUID.randomUUID(), payout, reference, attempts,
                new Correlation("corr", null));
        when(operations.lock(7L)).thenReturn(Optional.of(operation));
        return operation;
    }

    private void verifyCallback(String step, String outcome) {
        verify(outbox).enqueue(any(), eq(step), eq(outcome), any(), any(), any());
    }

    @Nested
    class PreAuthorisation {

        @Test
        void authorisedRecordsTheAuthorisationAndTellsOrder() {
            payment(PaymentStatus.REQUESTED);

            outcomes.apply(operation(OperationType.PREAUTH, "PENDING", 1), new ProviderResult.Done("auth_1", EXPIRES));

            verify(operations).finish(7L, "DONE");
            verify(payments).authorised(PAYMENT, "auth_1", EXPIRES);
            verifyCallback("PREAUTH", "AUTHORISED");
        }

        @Test
        void aRefusedCardEndsThePaymentWithTheReason() {
            payment(PaymentStatus.REQUESTED);

            outcomes.apply(operation(OperationType.PREAUTH, "PENDING", 1), new ProviderResult.Refused("CARD_REFUSED", "no"));

            verify(operations).finish(7L, "FAILED");
            verify(payments).setStatus(PAYMENT, PaymentStatus.REFUSED);
            verify(outbox).enqueue(any(), eq("PREAUTH"), eq("REFUSED"), eq("CARD_REFUSED"), eq("The card was refused."),
                    any());
        }

        @Test
        void aPendingAnswerIsAskedAgainLaterWithoutTellingOrder() {
            payment(PaymentStatus.REQUESTED);

            outcomes.apply(operation(OperationType.PREAUTH, "PENDING", 1), new ProviderResult.Pending());

            verify(operations).retryLater(eq(7L), any());
            verifyNoInteractions(outbox);
        }

        @Test
        void anOperationAlreadyResolvedIsNotAppliedTwice() {
            payment(PaymentStatus.AUTHORISED);

            outcomes.apply(operation(OperationType.PREAUTH, "DONE", 1), new ProviderResult.Done("auth_2", EXPIRES));

            verify(payments, never()).authorised(any(), any(), any());
            verifyNoInteractions(outbox);
        }
    }

    @Nested
    class ProviderUnavailable {

        @Test
        void theFirstFailuresAreRetriedSilently() {
            payment(PaymentStatus.REQUESTED);

            outcomes.failed(operation(OperationType.PREAUTH, "PENDING", 2), "timeout");

            verify(operations).retryLater(eq(7L), any());
            verify(payments, never()).setStatus(any(), any());
            verifyNoInteractions(outbox);
        }

        @Test
        void afterThreeFailuresOrderIsToldThePaymentIsPending() {
            payment(PaymentStatus.REQUESTED);

            outcomes.failed(operation(OperationType.PREAUTH, "PENDING", 3), "timeout");

            verify(payments).setStatus(PAYMENT, PaymentStatus.PENDING_PROVIDER);
            verify(outbox).enqueue(any(), eq("PREAUTH"), eq("PENDING"), eq("PROVIDER_UNAVAILABLE"), anyString(), any());
        }

        @Test
        void orderIsToldOnlyOnce() {
            payment(PaymentStatus.PENDING_PROVIDER);

            outcomes.failed(operation(OperationType.PREAUTH, "PENDING", 7), "timeout");

            verifyNoInteractions(outbox);
        }

        @Test
        void anOpenCircuitBreakerAlsoMakesThePaymentPending() {
            payment(PaymentStatus.REQUESTED);

            outcomes.notAttempted(operation(OperationType.PREAUTH, "PENDING", 0), Duration.ofSeconds(5), true);

            verify(operations).retryLaterNotAttempted(7L, Duration.ofSeconds(5));
            verifyCallback("PREAUTH", "PENDING");
        }

        @Test
        void aFullBulkheadIsNotAnOutage() {
            payment(PaymentStatus.REQUESTED);

            outcomes.notAttempted(operation(OperationType.PREAUTH, "PENDING", 0), Duration.ofSeconds(1), false);

            verifyNoInteractions(outbox);
        }
    }

    @Nested
    class OtherOperations {

        @Test
        void aCaptureMakesThePaymentCaptured() {
            payment(PaymentStatus.AUTHORISED);

            outcomes.apply(operation(OperationType.CAPTURE, "PENDING", 1), new ProviderResult.Done("auth_old", null));

            verify(payments).setStatus(PAYMENT, PaymentStatus.CAPTURED);
            verifyCallback("CAPTURE", "CAPTURED");
        }

        @Test
        void aRefusedReleaseStillMeansNothingIsHeld() {
            payment(PaymentStatus.AUTHORISED);

            outcomes.apply(operation(OperationType.RELEASE, "PENDING", 1), new ProviderResult.Refused("WRONG_STATE", "x"));

            verify(payments).setStatus(PAYMENT, PaymentStatus.RELEASED);
            verifyCallback("RELEASE", "RELEASED");
        }

        @Test
        void aNewCardReplacesTheAuthorisationAndTheOldOneIsCancelled() {
            payment(PaymentStatus.AUTHORISED);

            outcomes.apply(operation(OperationType.REAUTHORISE, "PENDING", 1), new ProviderResult.Done("auth_new", EXPIRES));

            verify(payments).authorised(PAYMENT, "auth_new", EXPIRES);
            verifyCallback("PREAUTH_RENEWAL", "AUTHORISED");
            verify(operations).enqueueVoid(eq(PAYMENT), any(), eq("auth_old"), any());
        }

        @Test
        void aRefusedNewCardKeepsTheCurrentAuthorisation() {
            payment(PaymentStatus.AUTHORISED);

            outcomes.apply(operation(OperationType.REAUTHORISE, "PENDING", 1), new ProviderResult.Refused("CARD_REFUSED", "x"));

            verify(payments, never()).authorised(any(), any(), any());
            verify(outbox).enqueue(any(), eq("PREAUTH_RENEWAL"), eq("REFUSED"), eq("CARD_REFUSED"),
                    eq("The new card was refused."), any());
        }

        @Test
        void cancellingAReplacedAuthorisationIsSilent() {
            payment(PaymentStatus.AUTHORISED);

            outcomes.apply(operation(OperationType.VOID, "PENDING", 1), new ProviderResult.Done(null, null));

            verify(payments, never()).setStatus(any(), any());
            verifyNoInteractions(outbox);
        }
    }

    @Nested
    class Payouts {

        @Test
        void orderHearsNothingWhileOtherPayoutsArePending() {
            payment(PaymentStatus.CAPTURED);
            when(payments.payoutsWithStatus(PAYMENT, "PENDING")).thenReturn(1L);

            outcomes.apply(operation(OperationType.PAYOUT, "PENDING", 1), new ProviderResult.Done("tr_1", null));

            verify(payments).payoutPaid(PAYOUT, "tr_1");
            verifyNoInteractions(outbox);
        }

        @Test
        void theLastPayoutMakesThePaymentPaidOut() {
            payment(PaymentStatus.CAPTURED);

            outcomes.apply(operation(OperationType.PAYOUT, "PENDING", 1), new ProviderResult.Done("tr_1", null));

            verify(payments).setStatus(PAYMENT, PaymentStatus.PAID_OUT);
            verifyCallback("PAYOUT", "PAID_OUT");
        }

        @Test
        void aRefusedPayoutIsReportedOnceAllAreFinal() {
            payment(PaymentStatus.CAPTURED);
            when(payments.payoutsWithStatus(PAYMENT, "FAILED")).thenReturn(1L);

            outcomes.apply(operation(OperationType.PAYOUT, "PENDING", 1), new ProviderResult.Refused("TRANSFER_REFUSED", "x"));

            verify(payments).payoutFailed(PAYOUT);
            verify(payments, never()).setStatus(any(), eq(PaymentStatus.PAID_OUT));
            verify(outbox).enqueue(any(), eq("PAYOUT"), eq("FAILED"), eq("PAYOUT_REFUSED"), anyString(), any());
            verify(outbox, never()).enqueue(any(), eq("PAYOUT"), eq("PAID_OUT"), isNull(), isNull(), any());
        }
    }
}
