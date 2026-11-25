package com.paymentengine.lock;

/** A held lock. close() releases it and NEVER throws -- it runs after the DB commit. */
public interface LockHandle extends AutoCloseable {
    @Override
    void close();
}
