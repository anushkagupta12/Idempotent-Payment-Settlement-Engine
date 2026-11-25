package com.paymentengine.idempotency;

public class IdempotencyConflictException extends RuntimeException {
    public IdempotencyConflictException(String key) {
        super("Idempotency-Key was reused with a different request payload");
    }
}
