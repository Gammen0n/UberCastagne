package com.ubercastagne.payment.api.dto;

import static org.assertj.core.api.Assertions.assertThat;

import com.ubercastagne.payment.domain.BeneficiaryType;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

/** Requests are checked against the contract's constraints before any business logic (SAD section 3.1). */
class DtosValidationTest {

    private static final ValidatorFactory FACTORY = Validation.buildDefaultValidatorFactory();
    private static final Validator VALIDATOR = FACTORY.getValidator();

    @AfterAll
    static void close() {
        FACTORY.close();
    }

    private static Set<String> invalidFields(Object request) {
        return VALIDATOR.validate(request).stream()
                .map(violation -> violation.getPropertyPath().toString())
                .collect(Collectors.toSet());
    }

    private static Dtos.Money eur(Integer cents) {
        return new Dtos.Money(cents, "EUR");
    }

    private static Dtos.CreatePayment payment(UUID orderId, Dtos.Money amount, String token, String callbackUrl) {
        return new Dtos.CreatePayment(orderId, amount, token, null, callbackUrl);
    }

    @Test
    void aCompleteRequestIsValid() {
        assertThat(invalidFields(payment(UUID.randomUUID(), eur(1000), "tok_ok", "http://order/x"))).isEmpty();
    }

    @Test
    void everyMissingFieldIsReported() {
        assertThat(invalidFields(payment(null, null, null, null)))
                .containsExactlyInAnyOrder("orderId", "amount", "paymentToken", "callbackUrl");
    }

    @Test
    void theAmountIsCheckedInside() {
        assertThat(invalidFields(payment(UUID.randomUUID(), new Dtos.Money(-1, "EUR"), "tok", "http://order/x")))
                .containsExactly("amount.amount");
        assertThat(invalidFields(payment(UUID.randomUUID(), new Dtos.Money(1000, "eur"), "tok", "http://order/x")))
                .containsExactly("amount.currency");
        assertThat(invalidFields(payment(UUID.randomUUID(), new Dtos.Money(1000, "EURO"), "tok", "http://order/x")))
                .containsExactly("amount.currency");
    }

    @Test
    void blankOrOversizedStringsAreRefused() {
        assertThat(invalidFields(payment(UUID.randomUUID(), eur(1000), " ", "http://order/x")))
                .containsExactly("paymentToken");
        assertThat(invalidFields(payment(UUID.randomUUID(), eur(1000), "t".repeat(256), "http://order/x")))
                .containsExactly("paymentToken");
        assertThat(invalidFields(payment(UUID.randomUUID(), eur(1000), "tok", "http://order/" + "x".repeat(2048))))
                .containsExactly("callbackUrl");
    }

    @Test
    void payoutsNeedOneToTenValidShares() {
        Dtos.Share platform = new Dtos.Share(BeneficiaryType.PLATFORM, null, eur(1000));

        assertThat(invalidFields(new Dtos.Payouts(List.of(platform)))).isEmpty();
        assertThat(invalidFields(new Dtos.Payouts(List.of()))).containsExactly("shares");
        assertThat(invalidFields(new Dtos.Payouts(Collections.nCopies(11, platform)))).containsExactly("shares");
        assertThat(invalidFields(new Dtos.Payouts(List.of(new Dtos.Share(null, null, eur(null))))))
                .containsExactlyInAnyOrder("shares[0].beneficiaryType", "shares[0].amount.amount");
    }

    @Test
    void aNewCardNeedsAToken() {
        assertThat(invalidFields(new Dtos.PaymentMethod("tok_new"))).isEmpty();
        assertThat(invalidFields(new Dtos.PaymentMethod(""))).containsExactly("paymentToken");
    }
}
