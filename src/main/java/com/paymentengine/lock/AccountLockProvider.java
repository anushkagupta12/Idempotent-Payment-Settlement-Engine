package com.paymentengine.lock;

/**
 * Port for per-account mutual exclusion. Keeps Redisson types out of the ledger code (DIP).
 * The lock is an optimization that reduces contention; correctness comes from the DB
 * ({@code @Version}, CHECK constraints, UNIQUE ledger entries), because Redis locks are not safe
 * across failover or long pauses.
 */
public interface AccountLockProvider {

    /**
     * @throws com.paymentengine.ledger.LockAcquisitionException on timeout OR backend failure,
     *         never returns null.
     */
    LockHandle acquire(String accountId, long waitMs);
}
