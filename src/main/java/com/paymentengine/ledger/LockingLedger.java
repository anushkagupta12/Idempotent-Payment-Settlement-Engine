package com.paymentengine.ledger;

import com.paymentengine.lock.AccountLockProvider;
import com.paymentengine.lock.LockHandle;
import com.paymentengine.model.PaymentResponse;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Takes both account locks in a fixed (lexicographic) order, then runs the settlement transaction.
 * The lock is held across the transaction's COMMIT (the proxy commits before settle() returns here),
 * and LockHandle.close() never throws, so a Redis outage cannot turn a committed payment into an
 * error.
 */
@Service
public class LockingLedger implements Ledger {

    private static final long LOCK_WAIT_MS = 2000;

    private final AccountLockProvider locks;
    private final SettlementExecutor settlement;

    public LockingLedger(AccountLockProvider locks, SettlementExecutor settlement) {
        this.locks = locks;
        this.settlement = settlement;
    }

    @Override
    public PaymentResponse transfer(UUID paymentId, String idempotencyKey, String src, String dst) {
        String first = src.compareTo(dst) <= 0 ? src : dst;
        String second = first.equals(src) ? dst : src;

        try (LockHandle ignoredFirst = locks.acquire(first, LOCK_WAIT_MS);
             LockHandle ignoredSecond = locks.acquire(second, LOCK_WAIT_MS)) {
            return settlement.settle(paymentId, idempotencyKey);
        }
    }
}
