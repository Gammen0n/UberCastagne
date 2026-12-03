package com.ubercastagne.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ubercastagne.payment.common.correlation.Correlation;
import com.ubercastagne.payment.domain.BeneficiaryType;
import com.ubercastagne.payment.domain.Operation;
import com.ubercastagne.payment.domain.OperationType;
import com.ubercastagne.payment.persistence.OperationRepository;
import com.ubercastagne.payment.persistence.PaymentRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The SQL of the repositories against PostgreSQL: concurrency, ordering, constraints and renewal selection. */
class RepositoryIT {

    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final Correlation CORRELATION = new Correlation("corr", null);

    private JdbcClient jdbc;
    private PaymentRepository payments;
    private OperationRepository operations;

    @BeforeEach
    void setUp() {
        jdbc = JdbcClient.create(TestDatabase.migrated());
        payments = new PaymentRepository(jdbc);
        operations = new OperationRepository(jdbc);
    }

    private UUID newPayment() {
        UUID id = UUID.randomUUID();
        assertThat(payments.insert(id, UUID.randomUUID(), 10_000, "EUR", "tok_ok", null, "http://order/x")).isTrue();
        return id;
    }

    private UUID authorised(Instant expiresAt, Instant captureAt) {
        UUID id = UUID.randomUUID();
        payments.insert(id, UUID.randomUUID(), 10_000, "EUR", "tok_ok", captureAt, "http://order/x");
        payments.authorised(id, "auth_" + id, expiresAt);
        return id;
    }

    private long enqueue(UUID paymentId, OperationType type) {
        operations.enqueue(paymentId, type, UUID.randomUUID(), null, CORRELATION);
        return jdbc.sql("SELECT max(id) FROM provider_operations WHERE payment_id = :id")
                .param("id", paymentId).query(Long.class).single();
    }

    @Nested
    class WorkQueue {

        @Test
        void parallelWorkersNeverTakeTheSameOperation() throws Exception {
            for (int i = 0; i < 200; i++) {
                enqueue(newPayment(), OperationType.PREAUTH);
            }
            Callable<List<Long>> worker = () -> {
                List<Long> taken = new ArrayList<>();
                List<Operation> batch;
                while (!(batch = operations.claimDue(7, LEASE)).isEmpty()) {
                    batch.forEach(operation -> taken.add(operation.id()));
                }
                return taken;
            };

            List<Long> all = new ArrayList<>();
            try (var executor = Executors.newFixedThreadPool(8)) {
                List<Future<List<Long>>> results = executor.invokeAll(java.util.Collections.nCopies(8, worker));
                for (Future<List<Long>> result : results) {
                    all.addAll(result.get());
                }
            }

            assertThat(all).hasSize(200);
            assertThat(new HashSet<>(all)).hasSize(200);
        }

        @Test
        void aLeasedOperationIsNotTakenAgainBeforeTheLeaseEnds() {
            enqueue(newPayment(), OperationType.PREAUTH);

            assertThat(operations.claimDue(10, LEASE)).hasSize(1);
            assertThat(operations.claimDue(10, LEASE)).isEmpty();
        }

        @Test
        void aRetryIsNotDueBeforeItsDelay() {
            long id = enqueue(newPayment(), OperationType.PREAUTH);
            operations.claimDue(10, LEASE);

            operations.retryLater(id, Duration.ofMinutes(1));

            assertThat(operations.claimDue(10, LEASE)).isEmpty();
        }

        @Test
        void theOperationsOfOnePaymentRunInOrder() {
            UUID payment = newPayment();
            long preauth = enqueue(payment, OperationType.PREAUTH);
            long release = enqueue(payment, OperationType.RELEASE);

            assertThat(operations.claimDue(10, LEASE)).extracting(Operation::id).containsExactly(preauth);

            operations.finish(preauth, "DONE");
            assertThat(operations.claimDue(10, LEASE)).extracting(Operation::id).containsExactly(release);
        }

        @Test
        void aPreAuthorisationThatNeverLeftCanBeCancelledButNotOnceSent() {
            UUID unsent = newPayment();
            enqueue(unsent, OperationType.PREAUTH);
            assertThat(operations.cancelUnsentPreauth(unsent)).isTrue();

            UUID sent = newPayment();
            enqueue(sent, OperationType.PREAUTH);
            operations.claimDue(10, LEASE);
            assertThat(operations.cancelUnsentPreauth(sent)).isFalse();
        }

        @Test
        void theCorrelationIsStoredWithTheOperation() {
            UUID payment = newPayment();
            Correlation correlation = new Correlation("corr-9", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
            operations.enqueue(payment, OperationType.PREAUTH, UUID.randomUUID(), null, correlation);

            assertThat(operations.claimDue(10, LEASE)).singleElement()
                    .extracting(Operation::correlation).isEqualTo(correlation);
        }
    }

    @Nested
    class Constraints {

        @Test
        void anOrderHasOnePayment() {
            UUID order = UUID.randomUUID();

            assertThat(payments.insert(UUID.randomUUID(), order, 1000, "EUR", "tok", null, "http://order/x")).isTrue();
            assertThat(payments.insert(UUID.randomUUID(), order, 1000, "EUR", "tok", null, "http://order/x")).isFalse();
        }

        @Test
        void onlyOneOperationOfEachTypeIsPendingForAPayment() {
            UUID payment = newPayment();
            enqueue(payment, OperationType.CAPTURE);

            assertThatThrownBy(() -> enqueue(payment, OperationType.CAPTURE))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }

        @Test
        void severalReplacedAuthorisationsCanBeCancelledAtOnce() {
            UUID payment = newPayment();

            operations.enqueueVoid(payment, UUID.randomUUID(), "auth_a", CORRELATION);
            operations.enqueueVoid(payment, UUID.randomUUID(), "auth_b", CORRELATION);

            assertThat(jdbc.sql("SELECT count(*) FROM provider_operations WHERE type = 'VOID'").query(Long.class).single())
                    .isEqualTo(2);
        }

        @Test
        void aBeneficiaryIsNeverPaidTwiceForOnePayment() {
            UUID payment = newPayment();
            UUID fighter = UUID.randomUUID();
            payments.insertPayout(UUID.randomUUID(), payment, BeneficiaryType.FIGHTER, fighter, 5000, UUID.randomUUID(), false);

            assertThatThrownBy(() -> payments.insertPayout(UUID.randomUUID(), payment, BeneficiaryType.FIGHTER, fighter,
                    5000, UUID.randomUUID(), false)).isInstanceOf(DataIntegrityViolationException.class);
        }

        @Test
        void thePlatformShareIsUniqueTooAlthoughItHasNoBeneficiary() {
            UUID payment = newPayment();
            payments.insertPayout(UUID.randomUUID(), payment, BeneficiaryType.PLATFORM, null, 1000, UUID.randomUUID(), false);

            assertThatThrownBy(() -> payments.insertPayout(UUID.randomUUID(), payment, BeneficiaryType.PLATFORM, null,
                    1000, UUID.randomUUID(), false)).isInstanceOf(DataIntegrityViolationException.class);
        }

        @Test
        void aRefundCannotExceedTheAmount() {
            UUID payment = newPayment();

            assertThatThrownBy(() -> payments.refunded(payment, 10_001)).isInstanceOf(DataIntegrityViolationException.class);
        }

        @Test
        void aRefusedPayoutStartsAgainUnderANewKey() {
            UUID payment = newPayment();
            UUID payout = UUID.randomUUID();
            payments.insertPayout(payout, payment, BeneficiaryType.FIGHTER, UUID.randomUUID(), 5000, UUID.randomUUID(), false);
            payments.payoutFailed(payout);
            UUID newKey = UUID.randomUUID();

            assertThat(payments.failedPayouts(payment)).containsExactly(payout);
            payments.retryPayout(payout, newKey);

            assertThat(payments.failedPayouts(payment)).isEmpty();
            assertThat(jdbc.sql("SELECT idempotency_key FROM payouts WHERE id = :id").param("id", payout)
                    .query(UUID.class).single()).isEqualTo(newKey);
        }
    }

    @Nested
    class Renewal {

        private final Instant soon = Instant.now().plus(Duration.ofHours(2));
        private final Instant limit = Instant.now().plus(Duration.ofHours(24));

        private Set<UUID> due() {
            return new HashSet<>(payments.dueForRenewal(limit));
        }

        @Test
        void anAuthorisationExpiringBeforeTheCaptureIsRenewed() {
            UUID payment = authorised(soon, null);

            assertThat(due()).contains(payment);
        }

        @Test
        void anAuthorisationExpiringLaterIsLeftAlone() {
            UUID payment = authorised(Instant.now().plus(Duration.ofDays(5)), null);

            assertThat(due()).doesNotContain(payment);
        }

        @Test
        void noRenewalWhenTheCaptureHappensBeforeExpiry() {
            UUID payment = authorised(soon, Instant.now().plus(Duration.ofHours(1)));

            assertThat(due()).doesNotContain(payment);
        }

        @Test
        void noSecondRenewalWhileOneIsPending() {
            UUID payment = authorised(soon, null);
            operations.enqueueRenewal(payment, UUID.randomUUID());

            assertThat(due()).doesNotContain(payment);
        }

        @Test
        void aRefusedRenewalWaitsForANewCardThenRenewalsResume() {
            UUID payment = authorised(soon, null);
            long renew = enqueue(payment, OperationType.RENEW);
            operations.finish(renew, "FAILED");

            assertThat(operations.lastRenewalRefused(payment)).isTrue();
            assertThat(due()).doesNotContain(payment);

            long newCard = enqueue(payment, OperationType.REAUTHORISE);
            operations.finish(newCard, "DONE");

            assertThat(operations.lastRenewalRefused(payment)).isFalse();
            assertThat(due()).contains(payment);
        }
    }
}
