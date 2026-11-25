package com.paymentengine.model;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * API result AND the payload stored in idempotency_keys for replay. Serialized as JSON, so null
 * fields (failureReason on success) and any characters in a failure reason are safe.
 */
public record PaymentResponse(
        String transactionId,
        TransactionStatus status,
        String failureReason,
        boolean replayed) {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public String serialize() {
        try {
            return MAPPER.writeValueAsString(this);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize PaymentResponse", e);
        }
    }

    public static PaymentResponse deserializeAsReplay(String json) {
        try {
            PaymentResponse stored = MAPPER.readValue(json, PaymentResponse.class);
            return new PaymentResponse(stored.transactionId(), stored.status(), stored.failureReason(), true);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Corrupt stored idempotency payload", e);
        }
    }
}
