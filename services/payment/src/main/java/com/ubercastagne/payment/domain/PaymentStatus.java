package com.ubercastagne.payment.domain;

public enum PaymentStatus {
    REQUESTED, AUTHORISED, PENDING_PROVIDER, REFUSED, CAPTURED, RELEASED, REFUNDED, PAID_OUT
}
