package com.paymentengine.idempotency;

import com.paymentengine.model.IdempotencyStatus;

/**
 * Port for exactly-once request ownership. The implementation must make {@link #begin} atomic across
 * all app instances and must survive a cache flush or restart (i.e. be durable).
 */
public interface IdempotencyStore {

    enum Outcome {
        /** Caller owns the key and must execute the request. */
        OWNER,
        /** Request already finished; replay {@code payload}. */
        REPLAY,
        /** Another request holds a live claim. */
        IN_PROGRESS
    }

    record Claim(Outcome outcome, String payload) {}

    /** @throws IdempotencyConflictException if the key was used with a different request hash. */
    Claim begin(String key, String requestHash);

    /**
     * Records the terminal outcome. MUST be called inside the same database transaction that commits
     * the money movement, so "money moved" and "key completed" can never diverge.
     */
    void finish(String key, IdempotencyStatus status, String responsePayload);

    /** Best-effort: lets a client retry right away after a transient failure. Never throws. */
    void releaseLease(String key);
}
