package com.ubercastagne.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.ubercastagne.payment.api.dto.Dtos;
import com.ubercastagne.payment.common.error.ApiException;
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
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** Business rules of the payment service, with the database, idempotency and outbox replaced by mocks. */
class PaymentServiceTest {

    private static final UUID ID = UUID.randomUUID();
    private static final UUID KEY = UUID.randomUUID();

    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final OperationRepository operations = mock(OperationRepository.class);
    private final IdempotencyService idempotency = mock(IdempotencyService.class);
    private final OutboxService outbox = mock(OutboxService.class);
    private PaymentService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        // Idempotency is tested on its own: here it just runs the action.
        when(idempotency.execute(any(), anyString(), anyString(), any()))
                .thenAnswer(call -> ((Supplier<StoredResponse>) call.getArgument(3)).get());
        PaymentProperties properties = new PaymentProperties(
                new PaymentProperties.Security("x".repeat(32), "issuer"),
                new PaymentProperties.Provider("http://provider", "y".repeat(32), Duration.ofMinutes(5),
                        Duration.ofMillis(500), Duration.ofSeconds(3)),
                new PaymentProperties.Callback(Set.of("order"), Duration.ofSeconds(2), 12, Duration.ofMinutes(5),
                        Duration.ofMillis(500), 50),
                new PaymentProperties.Worker(Duration.ofMillis(100), Duration.ofSeconds(30), Duration.ofSeconds(30),
                        Duration.ofHours(24), Duration.ofMinutes(1)));
        service = new PaymentService(payments, operations, idempotency, outbox, properties,
                new ObjectMapper().registerModule(new JavaTimeModule()));
    }

    private Payment given(PaymentStatus status) {
        Payment payment = new Payment(ID, UUID.randomUUID(), status, 10_000, "EUR", "tok_ok", "auth_1", null, null, 0, 0,
                "http://order:8080/internal/orders/x/events");
        when(payments.lock(ID)).thenReturn(Optional.of(payment));
        when(payments.find(ID)).thenReturn(Optional.of(payment));
        return payment;
    }

    private static Dtos.Money eur(int cents) {
        return new Dtos.Money(cents, "EUR");
    }

    private static ApiException error(Runnable action) {
        try {
            action.run();
        } catch (ApiException e) {
            return e;
        }
        throw new AssertionError("an ApiException was expected");
    }

    @Nested
    class Creation {

        private Dtos.CreatePayment request(int amount, String callbackUrl) {
            return new Dtos.CreatePayment(UUID.randomUUID(), eur(amount), "tok_ok", null, callbackUrl);
        }

        @Test
        void aValidRequestIsStoredAndThePreAuthorisationQueuedWithTheCallersKey() {
            when(payments.insert(any(), any(), anyInt(), anyString(), anyString(), any(), anyString())).thenReturn(true);
            when(payments.find(any())).thenAnswer(call -> Optional.of(new Payment(call.getArgument(0), UUID.randomUUID(),
                    PaymentStatus.REQUESTED, 10_000, "EUR", "tok_ok", null, null, null, 0, 0, "http://order/x")));

            StoredResponse response = service.create(KEY, request(10_000, "http://order:8080/internal/orders/x/events"));

            assertThat(response.status()).isEqualTo(202);
            verify(operations).enqueue(eq(response.paymentId()), eq(OperationType.PREAUTH), eq(KEY), isNull(), any());
        }

        @Test
        void aCallbackToAnUnknownHostIsRefused() {
            ApiException e = error(() -> service.create(KEY, request(10_000, "http://attacker.example/steal")));

            assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(e.slug()).isEqualTo("invalid-callback-url");
            verify(payments, never()).insert(any(), any(), anyInt(), any(), any(), any(), any());
        }

        @Test
        void aCallbackThatIsNotHttpIsRefused() {
            assertThat(error(() -> service.create(KEY, request(10_000, "file://order/etc/passwd"))).slug())
                    .isEqualTo("invalid-callback-url");
            assertThat(error(() -> service.create(KEY, request(10_000, "not a url"))).slug())
                    .isEqualTo("invalid-callback-url");
        }

        @Test
        void aZeroAmountIsRefused() {
            assertThat(error(() -> service.create(KEY, request(0, "http://order/x"))).slug()).isEqualTo("invalid-amount");
        }

        @Test
        void anOrderCannotHaveTwoPayments() {
            when(payments.insert(any(), any(), anyInt(), anyString(), anyString(), any(), anyString())).thenReturn(false);

            ApiException e = error(() -> service.create(KEY, request(10_000, "http://order/x")));

            assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT);
            verify(operations, never()).enqueue(any(), any(), any(), any(), any());
        }
    }

    @Nested
    class Capture {

        @Test
        void anAuthorisedPaymentIsCaptured() {
            given(PaymentStatus.AUTHORISED);

            assertThat(service.capture(KEY, ID).status()).isEqualTo(202);
            verify(operations).enqueue(eq(ID), eq(OperationType.CAPTURE), eq(KEY), isNull(), any());
        }

        @Test
        void onlyAnAuthorisedPaymentCanBeCaptured() {
            for (PaymentStatus status : List.of(PaymentStatus.REQUESTED, PaymentStatus.PENDING_PROVIDER,
                    PaymentStatus.REFUSED, PaymentStatus.RELEASED, PaymentStatus.CAPTURED)) {
                given(status);
                assertThat(error(() -> service.capture(KEY, ID)).status()).as(status.name()).isEqualTo(HttpStatus.CONFLICT);
            }
        }

        @Test
        void aCaptureIsRefusedWhileAReleaseIsInProgress() {
            given(PaymentStatus.AUTHORISED);
            when(operations.hasActive(eq(ID), any())).thenReturn(true);

            assertThat(error(() -> service.capture(KEY, ID)).status()).isEqualTo(HttpStatus.CONFLICT);
        }

        @Test
        void anUnknownPaymentIs404() {
            when(payments.lock(ID)).thenReturn(Optional.empty());

            assertThat(error(() -> service.capture(KEY, ID)).status()).isEqualTo(HttpStatus.NOT_FOUND);
        }
    }

    @Nested
    class Release {

        @Test
        void aPreAuthorisationThatNeverLeftIsCancelledWithoutCallingTheProvider() {
            given(PaymentStatus.REQUESTED);
            when(operations.cancelUnsentPreauth(ID)).thenReturn(true);

            service.release(KEY, ID);

            verify(payments).setStatus(ID, PaymentStatus.RELEASED);
            verify(outbox).enqueue(any(), eq("RELEASE"), eq("RELEASED"), isNull(), isNull(), any());
            verify(operations, never()).enqueue(any(), eq(OperationType.RELEASE), any(), any(), any());
        }

        @Test
        void anUncertainPreAuthorisationIsReleasedAfterItsOutcome() {
            given(PaymentStatus.PENDING_PROVIDER);
            when(operations.cancelUnsentPreauth(ID)).thenReturn(false);

            service.release(KEY, ID);

            verify(operations).enqueue(eq(ID), eq(OperationType.RELEASE), eq(KEY), isNull(), any());
        }

        @Test
        void aRefusedPaymentHasNothingToReleaseButOrderStillGetsTheAnswer() {
            given(PaymentStatus.REFUSED);

            service.release(KEY, ID);

            verify(outbox).enqueue(any(), eq("RELEASE"), eq("RELEASED"), isNull(), isNull(), any());
            verify(operations, never()).enqueue(any(), any(), any(), any(), any());
        }

        @Test
        void releasingTwiceIsAccepted() {
            given(PaymentStatus.RELEASED);

            assertThat(service.release(KEY, ID).status()).isEqualTo(202);
            verify(operations, never()).enqueue(any(), any(), any(), any(), any());
        }

        @Test
        void aCapturedPaymentMustBeRefundedNotReleased() {
            given(PaymentStatus.CAPTURED);

            assertThat(error(() -> service.release(KEY, ID)).status()).isEqualTo(HttpStatus.CONFLICT);
        }
    }

    @Nested
    class Refund {

        @Test
        void aCapturedPaymentIsRefunded() {
            given(PaymentStatus.CAPTURED);

            service.refund(KEY, ID);

            verify(operations).enqueue(eq(ID), eq(OperationType.REFUND), eq(KEY), isNull(), any());
        }

        @Test
        void onlyACapturedPaymentCanBeRefunded() {
            given(PaymentStatus.AUTHORISED);

            assertThat(error(() -> service.refund(KEY, ID)).status()).isEqualTo(HttpStatus.CONFLICT);
        }

        @Test
        void noRefundOncePayoutsStarted() {
            given(PaymentStatus.CAPTURED);
            when(payments.hasPayouts(ID)).thenReturn(true);

            assertThat(error(() -> service.refund(KEY, ID)).status()).isEqualTo(HttpStatus.CONFLICT);
        }
    }

    @Nested
    class Payouts {

        private Dtos.Share share(BeneficiaryType type, UUID beneficiary, int cents) {
            return new Dtos.Share(type, beneficiary, eur(cents));
        }

        @Test
        void eachShareBecomesAPayoutAndAZeroShareNeedsNoTransfer() {
            given(PaymentStatus.CAPTURED);
            Dtos.Payouts request = new Dtos.Payouts(List.of(
                    share(BeneficiaryType.FIGHTER, UUID.randomUUID(), 8_000),
                    share(BeneficiaryType.REFEREE, UUID.randomUUID(), 0),
                    share(BeneficiaryType.PLATFORM, null, 2_000)));

            service.payouts(KEY, ID, request);

            verify(payments, times(3)).insertPayout(any(), eq(ID), any(), any(), anyInt(), any(), anyBoolean());
            verify(payments).insertPayout(any(), eq(ID), eq(BeneficiaryType.REFEREE), any(), eq(0), any(), eq(true));
            verify(operations, times(2)).enqueue(eq(ID), eq(OperationType.PAYOUT), any(), any(), any());
        }

        @Test
        void sharesMustAddUpToTheCapturedAmount() {
            given(PaymentStatus.CAPTURED);
            Dtos.Payouts request = new Dtos.Payouts(List.of(share(BeneficiaryType.PLATFORM, null, 9_999)));

            ApiException e = error(() -> service.payouts(KEY, ID, request));

            assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(e.getMessage()).contains("9999", "10000");
        }

        @Test
        void onlyThePlatformShareHasNoBeneficiary() {
            given(PaymentStatus.CAPTURED);

            assertThat(error(() -> service.payouts(KEY, ID, new Dtos.Payouts(List.of(
                    share(BeneficiaryType.FIGHTER, null, 10_000))))).slug()).isEqualTo("invalid-shares");
            assertThat(error(() -> service.payouts(KEY, ID, new Dtos.Payouts(List.of(
                    share(BeneficiaryType.PLATFORM, UUID.randomUUID(), 10_000))))).slug()).isEqualTo("invalid-shares");
        }

        @Test
        void aBeneficiaryAppearsOnlyOnce() {
            given(PaymentStatus.CAPTURED);
            UUID fighter = UUID.randomUUID();

            assertThat(error(() -> service.payouts(KEY, ID, new Dtos.Payouts(List.of(
                    share(BeneficiaryType.FIGHTER, fighter, 5_000),
                    share(BeneficiaryType.FIGHTER, fighter, 5_000))))).slug()).isEqualTo("invalid-shares");
        }

        @Test
        void sharesUseThePaymentsCurrency() {
            given(PaymentStatus.CAPTURED);

            assertThat(error(() -> service.payouts(KEY, ID, new Dtos.Payouts(List.of(
                    new Dtos.Share(BeneficiaryType.PLATFORM, null, new Dtos.Money(10_000, "USD")))))).slug())
                    .isEqualTo("invalid-shares");
        }

        @Test
        void payoutsNeedACapturedPaymentAndHappenOnce() {
            given(PaymentStatus.AUTHORISED);
            Dtos.Payouts request = new Dtos.Payouts(List.of(share(BeneficiaryType.PLATFORM, null, 10_000)));
            assertThat(error(() -> service.payouts(KEY, ID, request)).status()).isEqualTo(HttpStatus.CONFLICT);

            given(PaymentStatus.CAPTURED);
            when(payments.hasPayouts(ID)).thenReturn(true);
            assertThat(error(() -> service.payouts(KEY, ID, request)).status()).isEqualTo(HttpStatus.CONFLICT);
        }
    }

    @Nested
    class Recovery {

        @Test
        void aNewCardIsPreAuthorisedAfterARefusedRenewal() {
            given(PaymentStatus.AUTHORISED);
            when(operations.lastRenewalRefused(ID)).thenReturn(true);

            service.replacePaymentMethod(KEY, ID, new Dtos.PaymentMethod("tok_new"));

            verify(payments).replacePaymentToken(ID, "tok_new");
            verify(operations).enqueue(eq(ID), eq(OperationType.REAUTHORISE), eq(KEY), isNull(), any());
        }

        @Test
        void aNewCardIsRefusedWhenNoRenewalWasRefused() {
            given(PaymentStatus.AUTHORISED);
            when(operations.lastRenewalRefused(ID)).thenReturn(false);

            assertThat(error(() -> service.replacePaymentMethod(KEY, ID, new Dtos.PaymentMethod("tok_new"))).status())
                    .isEqualTo(HttpStatus.CONFLICT);
            verify(payments, never()).replacePaymentToken(any(), any());
        }

        @Test
        void refusedPayoutsAreSentAgainUnderNewKeys() {
            given(PaymentStatus.CAPTURED);
            UUID first = UUID.randomUUID();
            UUID second = UUID.randomUUID();
            when(payments.failedPayouts(ID)).thenReturn(List.of(first, second));

            service.retryPayouts(KEY, ID);

            verify(payments).retryPayout(eq(first), any());
            verify(payments).retryPayout(eq(second), any());
            verify(operations, times(2)).enqueue(eq(ID), eq(OperationType.PAYOUT), any(), any(), any());
        }

        @Test
        void thereIsNothingToRetryWithoutARefusedPayout() {
            given(PaymentStatus.CAPTURED);
            when(payments.failedPayouts(ID)).thenReturn(List.of());

            assertThatThrownBy(() -> service.retryPayouts(KEY, ID)).isInstanceOf(ApiException.class)
                    .extracting(e -> ((ApiException) e).status()).isEqualTo(HttpStatus.CONFLICT);
        }
    }
}
