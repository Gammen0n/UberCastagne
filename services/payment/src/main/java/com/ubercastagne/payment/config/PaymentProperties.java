package com.ubercastagne.payment.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("payment")
public record PaymentProperties(
        @Valid @NotNull Security security,
        @Valid @NotNull Provider provider,
        @Valid @NotNull Callback callback,
        @Valid @NotNull Worker worker) {

    public record Security(
            @NotBlank @Size(min = 32, message = "must be at least 32 characters (HS256)") String jwtSecret,
            @NotBlank String issuer) {
    }

    public record Provider(
            @NotBlank String baseUrl,
            @NotBlank @Size(min = 32, message = "must be at least 32 characters") String webhookSecret,
            @NotNull Duration webhookTolerance,
            @NotNull Duration connectTimeout,
            @NotNull Duration readTimeout) {
    }

    public record Callback(
            @NotEmpty Set<String> allowedHosts,
            @NotNull Duration timeout,
            @Min(1) int maxAttempts,
            @NotNull Duration maxBackoff,
            @NotNull Duration pollInterval,
            @Min(1) int batchSize) {
    }

    public record Worker(
            @NotNull Duration pollInterval,
            @NotNull Duration lease,
            @NotNull Duration maxBackoff,
            @NotNull Duration renewalMargin,
            @NotNull Duration renewalScanInterval) {
    }
}
