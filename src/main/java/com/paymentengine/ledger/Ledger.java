package com.paymentengine.ledger;

import com.paymentengine.model.PaymentResponse;

import java.util.UUID;

/** Port for moving money atomically. */
public interface Ledger {

    /**
     * Debits source, credits target, posts both ledger entries, completes the payment and its
     * idempotency record, and writes the outbox event -- all in ONE transaction.
     *
     * @throws InsufficientFundsException nothing was changed
     * @throws LockAcquisitionException   nothing was changed (timeout or lock backend down)
     */
    PaymentResponse transfer(UUID paymentId, String idempotencyKey, String sourceAccountId, String targetAccountId);
}
