package com.paymentengine.lock;

import redis.embedded.RedisServer;
import com.paymentengine.ledger.LockAcquisitionException;
import com.paymentengine.model.PaymentResponse;
import com.paymentengine.model.TransactionStatus;
import com.paymentengine.service.PaymentService;
import com.paymentengine.service.ReconciliationService;
import com.paymentengine.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Exercises the REAL Redisson provider against a real redis-server process, including scenario (f):
 * Redis going down mid-flight and coming back.
 */
@SpringBootTest(properties = {
        "app.lock.redisson.enabled=true",
        "app.background.enabled=false",
        "app.kafka.create-topics=false",
        "payment.gateway.simulated-failure-rate=0.0"
})
class RedissonLockingTest extends PostgresIntegrationTest {

    private static final int REDIS_PORT = freePort();
    private static RedisServer redis;

    static {
        try {
            redis = RedisServer.newRedisServer().port(REDIS_PORT).build();
            redis.start();
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @DynamicPropertySource
    static void redisProps(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", () -> "localhost");
        registry.add("spring.data.redis.port", () -> REDIS_PORT);
    }

    @AfterAll
    static void stopRedis() throws IOException {
        try { redis.stop(); } catch (Exception ignored) { }
    }

    @Autowired AccountLockProvider locks;
    @Autowired PaymentService service;
    @Autowired ReconciliationService reconciliation;

    @Test
    void realRedisson_isTheActiveProvider_andLockIsMutuallyExclusive() throws Exception {
        assertThat(locks).isInstanceOf(RedissonAccountLockProvider.class);

        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<?> holder = pool.submit(() -> {
            try (LockHandle ignored = locks.acquire("ACC-123", 1000)) {
                held.countDown();
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();

        // A different thread cannot take the same account lock while it is held...
        Future<Object> contender = pool.submit(() -> locks.acquire("ACC-123", 300));
        assertThatThrownBy(() -> contender.get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(LockAcquisitionException.class);

        // ...but a different account is independent.
        try (LockHandle other = locks.acquire("ACC-456", 500)) {
            assertThat(other).isNotNull();
        }

        release.countDown();
        holder.get(5, TimeUnit.SECONDS);

        // After release it is available again.
        try (LockHandle again = locks.acquire("ACC-123", 1000)) {
            assertThat(again).isNotNull();
        }
        pool.shutdownNow();
    }

    @Test
    void oppositeDirection_underRealRedisson_noDeadlock_noDrift() throws Exception {
        int perDirection = 40;
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger completed = new AtomicInteger();
        AtomicInteger retryable = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < perDirection; i++) {
            final int id = i;
            futures.add(pool.submit(() -> pay(go, completed, retryable, "alice", "ab-" + id, "ACC-123", "ACC-456")));
            futures.add(pool.submit(() -> pay(go, completed, retryable, "bob", "ba-" + id, "ACC-456", "ACC-123")));
        }
        go.countDown();
        for (Future<?> f : futures) f.get(90, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertThat(completed.get() + retryable.get()).isEqualTo(perDirection * 2);
        assertThat(balance("ACC-123") + balance("ACC-456")).isEqualTo(150_000);
        assertThat(count("ledger_entries")).isEqualTo(completed.get() * 2L);
        assertThat(reconciliation.reconcile().healthy()).isTrue();
    }

    private void pay(CountDownLatch go, AtomicInteger ok, AtomicInteger retryable,
                     String principal, String key, String src, String dst) {
        try {
            go.await();
            service.processPayment(principal, key, src, dst, 10);
            ok.incrementAndGet();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (LockAcquisitionException | org.springframework.dao.OptimisticLockingFailureException e) {
            retryable.incrementAndGet();
        }
    }

    /** Scenario (f): Redis dies -> clean retryable failure, nothing stuck, retry succeeds once it is back. */
    @Test
    void redisDown_failsClosed_leavesNothingStuck_andRetrySucceedsAfterRecovery() throws Exception {
        redis.stop();
        try {
            assertThatThrownBy(() -> service.processPayment("alice", "redis-down", "ACC-123", "ACC-456", 2500))
                    .isInstanceOf(LockAcquisitionException.class);

            // No money moved, no ledger rows, and the key is NOT left blocking: the lease was released.
            assertThat(balance("ACC-123")).isEqualTo(100_000);
            assertThat(count("ledger_entries")).isZero();
            Boolean leaseReleased = jdbc.queryForObject(
                    "SELECT locked_until <= now() AND status = 'IN_PROGRESS' FROM idempotency_keys", Boolean.class);
            assertThat(leaseReleased).as("lease released so the client can retry immediately").isTrue();
        } finally {
            redis.start();
        }

        PaymentResponse retry = awaitSuccess(() ->
                service.processPayment("alice", "redis-down", "ACC-123", "ACC-456", 2500));

        assertThat(retry.status()).isEqualTo(TransactionStatus.COMPLETED);
        assertThat(balance("ACC-123")).isEqualTo(97_500);
        assertThat(balance("ACC-456")).isEqualTo(52_500);
        assertThat(count("payment_transactions")).as("same payment row reused").isEqualTo(1);
        assertThat(count("ledger_entries")).isEqualTo(2);
        assertThat(reconciliation.reconcile().healthy()).isTrue();
    }

    /** Redisson reconnects asynchronously after a restart; allow it a bounded window. */
    private PaymentResponse awaitSuccess(Callable<PaymentResponse> call) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000;
        Exception last = null;
        while (System.currentTimeMillis() < deadline) {
            try {
                return call.call();
            } catch (LockAcquisitionException e) {
                last = e;
                Thread.sleep(500);
            }
        }
        throw new AssertionError("Redisson did not recover within 30s", last);
    }

    private static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
