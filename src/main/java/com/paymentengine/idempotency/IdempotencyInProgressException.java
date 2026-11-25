package com.paymentengine.idempotency;

public class IdempotencyInProgressException extends RuntimeException {
    public IdempotencyInProgressException(String key) {
        super("A request with this Idempotency-Key is already being processed");
    }
}
