package com.paymentengine.ledger;

public class LockAcquisitionException extends RuntimeException {
    public LockAcquisitionException(String accountId) {
        super("Could not acquire lock for account " + accountId + " within timeout (high contention)");
    }

    public LockAcquisitionException(String accountId, Throwable cause) {
        super("Could not acquire lock for account " + accountId + " (lock backend unavailable)", cause);
    }
}
