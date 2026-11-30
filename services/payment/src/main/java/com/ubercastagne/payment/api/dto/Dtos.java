package com.ubercastagne.payment.api.dto;

import com.ubercastagne.payment.domain.BeneficiaryType;
import com.ubercastagne.payment.domain.Payment;
import com.ubercastagne.payment.domain.PaymentStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Request and response bodies of openapi/payment.yaml. */
public final class Dtos {

    private Dtos() {
    }

    public record Money(
            @NotNull @Min(0) Integer amount,
            @NotNull @Pattern(regexp = "[A-Z]{3}") String currency) {
    }

    public record CreatePayment(
            @NotNull UUID orderId,
            @NotNull @Valid Money amount,
            @NotBlank @Size(max = 255) String paymentToken,
            Instant captureAt,
            @NotBlank @Size(max = 2048) String callbackUrl) {
    }

    public record PaymentMethod(@NotBlank @Size(max = 255) String paymentToken) {
    }

    public record Share(
            @NotNull BeneficiaryType beneficiaryType,
            UUID beneficiaryId,
            @NotNull @Valid Money amount) {
    }

    public record Payouts(@NotEmpty @Size(max = 10) List<@Valid Share> shares) {
    }

    public record PaymentView(
            UUID id,
            UUID orderId,
            PaymentStatus status,
            Money amount,
            Money refunded,
            Instant authorisationExpiresAt,
            Instant captureAt,
            int attempts) {

        public static PaymentView of(Payment payment) {
            return new PaymentView(
                    payment.id(),
                    payment.orderId(),
                    payment.status(),
                    new Money(payment.amountCents(), payment.currency()),
                    new Money(payment.refundedCents(), payment.currency()),
                    payment.authorisationExpiresAt(),
                    payment.captureAt(),
                    payment.attempts());
        }
    }
}
