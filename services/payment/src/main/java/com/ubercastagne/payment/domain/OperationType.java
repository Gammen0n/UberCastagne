package com.ubercastagne.payment.domain;

public enum OperationType {
    PREAUTH, RENEW, CAPTURE, RELEASE, REFUND, PAYOUT,
    /** Pre-authorisation on a new card, after a refused renewal. */
    REAUTHORISE,
    /** Cancellation of an authorisation replaced by REAUTHORISE. */
    VOID
}
