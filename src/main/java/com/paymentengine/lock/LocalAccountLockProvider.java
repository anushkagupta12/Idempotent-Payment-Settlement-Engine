package com.paymentengine.lock;

import com.paymentengine.ledger.LockAcquisitionException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * In-JVM lock used when {@code app.lock.redisson.enabled=false} (tests, single-node dev).
 * NOT cluster-safe -- correctness still holds because the DB layer does not rely on the lock.
 */
@Component
@ConditionalOnProperty(name = "app.lock.redisson.enabled", havingValue = "false")
public class LocalAccountLockProvider implements AccountLockProvider {

    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    @Override
    public LockHandle acquire(String accountId, long waitMs) {
        ReentrantLock lock = locks.computeIfAbsent(accountId, k -> new ReentrantLock());
        try {
            if (!lock.tryLock(waitMs, TimeUnit.MILLISECONDS)) {
                throw new LockAcquisitionException(accountId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LockAcquisitionException(accountId, e);
        }
        return lock::unlock;
    }
}
