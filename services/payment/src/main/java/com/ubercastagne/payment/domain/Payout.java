package com.ubercastagne.payment.domain;

import java.util.UUID;

public record Payout(UUID id, UUID paymentId, BeneficiaryType beneficiaryType, UUID beneficiaryId, int amountCents) {
}
