package com.tomato.live.domain;

public enum PaymentEventOutcome {
    PROCESSED,
    PAYMENT_AFTER_CANCEL,
    REJECTED_AMOUNT_MISMATCH,
    IGNORED
}
