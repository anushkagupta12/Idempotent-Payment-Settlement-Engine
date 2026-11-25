package com.paymentengine.lock;

import com.paymentengine.ledger.LockAcquisitionException;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * leaseTime = -1 enables Redisson's watchdog: the lease is renewed every ~10s (30s default timeout)
 * for as long as this JVM is alive and the lock is held. If the JVM dies, renewal stops and the lock
 * expires. The flip side: a thread hung inside the DB call holds the lock indefinitely, which is why
 * the datasource sets statement_timeout / lock_timeout.
 */
@Component
@ConditionalOnProperty(name = "app.lock.redisson.enabled", havingValue = "true", matchIfMissing = true)
public class RedissonAccountLockProvider implements AccountLockProvider {

    private static final Logger log = LoggerFactory.getLogger(RedissonAccountLockProvider.class);

    private final RedissonClient redisson;

    public RedissonAccountLockProvider(RedissonClient redisson) {
        this.redisson = redisson;
    }

    @Override
    public LockHandle acquire(String accountId, long waitMs) {
        RLock lock = redisson.getLock("lock:account:" + accountId);
        boolean acquired;
        try {
            acquired = lock.tryLock(waitMs, -1, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LockAcquisitionException(accountId, e);
        } catch (RuntimeException e) {          // Redis down / timeout: fail closed with a clean 503
            throw new LockAcquisitionException(accountId, e);
        }
        if (!acquired) {
            throw new LockAcquisitionException(accountId);
        }
        return () -> {
            try {
                if (lock.isHeldByCurrentThread()) {
                    lock.unlock();
                }
            } catch (RuntimeException e) {
                // Runs after the DB commit; must not change the payment outcome. The watchdog
                // timeout releases the lock if Redis was unreachable.
                log.warn("Unlock failed for account {}; it will be released by lease expiry", accountId, e);
            }
        };
    }
}
