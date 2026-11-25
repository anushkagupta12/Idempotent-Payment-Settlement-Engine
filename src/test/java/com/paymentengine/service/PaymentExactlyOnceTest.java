package com.paymentengine.service;

import com.paymentengine.idempotency.IdempotencyInProgressException;
import com.paymentengine.idempotency.IdempotencyStore;
import com.paymentengine.model.PaymentResponse;
import com.paymentengine.model.TransactionStatus;
import com.paymentengine.repository.IdempotencyKeyRepository;
import com.paymentengine.support.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Scenarios (a), (b), (c), (d) from the review, against real PostgreSQL. */
class PaymentExactlyOnceTest extends PostgresIntegrationTest {

    @Autowired PaymentService service;
    @Autowired ReconciliationService reconciliation;
    @Autowired IdempotencyStore idempotencyStore;
    @Autowired IdempotencyKeyRepository idempotencyRepo;

    @Test
    void happyPath_movesMoneyOnce_andLedgerBalances() {
        PaymentResponse r = service.processPayment("alice", "k1", "ACC-123", "ACC-456", 1500);

        assertThat(r.status()).isEqualTo(TransactionStatus.COMPLETED);
        assertThat(r.replayed()).isFalse();
        assertThat(balance("ACC-123")).isEqualTo(98_500);
        assertThat(balance("ACC-456")).isEqualTo(51_500);
        assertThat(count("ledger_entries")).isEqualTo(2);
        assertThat(count("outbox_events")).isEqualTo(1);
        assertThat(reconciliation.reconcile().healthy()).isTrue();
    }

    @Test
    void replay_returnsSameTransaction_withoutMovingMoneyAgain() {
        PaymentResponse first = service.processPayment("alice", "k1", "ACC-123", "ACC-456", 1500);
        PaymentResponse second = service.processPayment("alice", "k1", "ACC-123", "ACC-456", 1500);

        assertThat(second.replayed()).isTrue();
        assertThat(second.transactionId()).isEqualTo(first.transactionId());
        assertThat(balance("ACC-123")).isEqualTo(98_500);
        assertThat(count("payment_transactions")).isEqualTo(1);
    }

    @Test
    void sameKeyDifferentPayload_isRejected() {
        service.processPayment("alice", "k1", "ACC-123", "ACC-456", 1500);
        assertThatThrownBy(() -> service.processPayment("alice", "k1", "ACC-123", "ACC-456", 9999))
                .isInstanceOf(com.paymentengine.idempotency.IdempotencyConflictException.class);
    }

    /** (a) 25 concurrent requests, same Idempotency-Key. */
    @Test
    void sameKey_25Concurrent_executesExactlyOnce() throws Exception {
        int n = 25;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Object>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            futures.add(pool.submit(() -> {
                go.await();
                try {
                    return service.processPayment("alice", "same-key", "ACC-123", "ACC-456", 1000);
                } catch (IdempotencyInProgressException e) {
                    return e;
                }
            }));
        }
        go.countDown();

        int owners = 0, replays = 0, inProgress = 0;
        for (Future<Object> f : futures) {
            Object o = f.get(30, TimeUnit.SECONDS);
            if (o instanceof PaymentResponse r) {
                if (r.replayed()) replays++; else owners++;
            } else {
                inProgress++;
            }
        }
        pool.shutdownNow();

        assertThat(owners).as("exactly one request executes").isEqualTo(1);
        assertThat(owners + replays + inProgress).isEqualTo(n);
        assertThat(count("payment_transactions")).isEqualTo(1);
        assertThat(count("ledger_entries")).isEqualTo(2);
        assertThat(balance("ACC-123")).isEqualTo(99_000);
        assertThat(balance("ACC-456")).isEqualTo(51_000);
    }

    /** (b) opposite-direction transfers at the same instant: no deadlock, no drift. */
    @Test
    void oppositeDirectionTransfers_noDeadlock_noDrift() throws Exception {
        int perDirection = 100;
        ExecutorService pool = Executors.newFixedThreadPool(32);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger completed = new AtomicInteger();
        AtomicInteger retryable = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < perDirection; i++) {
            final int id = i;
            futures.add(pool.submit(() -> run(go, completed, retryable,
                    "alice", "ab-" + id, "ACC-123", "ACC-456", 10)));
            futures.add(pool.submit(() -> run(go, completed, retryable,
                    "bob", "ba-" + id, "ACC-456", "ACC-123", 10)));
        }
        go.countDown();
        for (Future<?> f : futures) f.get(60, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertThat(completed.get() + retryable.get()).isEqualTo(perDirection * 2);
        assertThat(balance("ACC-123") + balance("ACC-456")).as("money is conserved").isEqualTo(150_000);
        assertThat(count("ledger_entries")).isEqualTo(completed.get() * 2L);
        assertThat(reconciliation.reconcile().healthy()).isTrue();
        // A->B and B->A of equal size cancel: balances return to start when counts are equal.
        assertThat(completed.get()).as("most requests should succeed under the lock").isGreaterThan(perDirection);
    }

    private void run(CountDownLatch go, AtomicInteger completed, AtomicInteger retryable,
                     String principal, String key, String src, String dst, long amount) {
        try {
            go.await();
            service.processPayment(principal, key, src, dst, amount);
            completed.incrementAndGet();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (com.paymentengine.ledger.LockAcquisitionException
                 | org.springframework.dao.OptimisticLockingFailureException e) {
            retryable.incrementAndGet(); // legitimately retryable, never a partial write
        }
    }

    /** (d) insufficient funds: terminal FAILED, no balance change, replayable. */
    @Test
    void insufficientFunds_failsCleanly_andIsReplayed() {
        PaymentResponse r = service.processPayment("bob", "poor", "ACC-456", "ACC-123", 999_999);

        assertThat(r.status()).isEqualTo(TransactionStatus.FAILED);
        assertThat(r.failureReason()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(balance("ACC-456")).isEqualTo(50_000);
        assertThat(count("ledger_entries")).isZero();

        PaymentResponse replay = service.processPayment("bob", "poor", "ACC-456", "ACC-123", 999_999);
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.status()).isEqualTo(TransactionStatus.FAILED);
    }

    /** (c) crash after the claim: key blocks until the lease expires, then a retry completes it. */
    @Test
    void crashAfterClaim_isRecoveredAfterLeaseExpiry() {
        String key = "alice:crash-1";
        String hash = PaymentService.hashRequest("ACC-123", "ACC-456", 2000);

        // The "crashed" process claimed the key and died before doing anything.
        assertThat(idempotencyStore.begin(key, hash).outcome()).isEqualTo(IdempotencyStore.Outcome.OWNER);

        assertThatThrownBy(() -> service.processPayment("alice", "crash-1", "ACC-123", "ACC-456", 2000))
                .as("lease still live -> retry is told to wait")
                .isInstanceOf(IdempotencyInProgressException.class);

        idempotencyRepo.expireLease(key); // time passes

        PaymentResponse r = service.processPayment("alice", "crash-1", "ACC-123", "ACC-456", 2000);
        assertThat(r.status()).isEqualTo(TransactionStatus.COMPLETED);
        assertThat(balance("ACC-123")).isEqualTo(98_000);
        assertThat(count("payment_transactions")).isEqualTo(1);
    }

    /** (c) crash AFTER money committed: a retry must replay, never pay twice. */
    @Test
    void crashAfterCommit_retryReplaysInsteadOfPayingTwice() {
        service.processPayment("alice", "late-crash", "ACC-123", "ACC-456", 3000);
        // Simulate: client never saw the response, and the lease is irrelevant because the row is COMPLETED.
        idempotencyRepo.expireLease("alice:late-crash");

        PaymentResponse retry = service.processPayment("alice", "late-crash", "ACC-123", "ACC-456", 3000);

        assertThat(retry.replayed()).isTrue();
        assertThat(balance("ACC-123")).isEqualTo(97_000);
        assertThat(count("ledger_entries")).isEqualTo(2);
    }

    @Test
    void ledgerHardBackstop_rejectsDoublePosting() {
        service.processPayment("alice", "k1", "ACC-123", "ACC-456", 1000);
        String txId = jdbc.queryForObject("SELECT id::text FROM payment_transactions", String.class);

        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO ledger_entries (id, transaction_id, account_id, entry_type, amount_cents) " +
                        "VALUES (gen_random_uuid(), ?::uuid, 'ACC-123', 'DEBIT', 1000)", txId))
                .hasMessageContaining("uq_ledger_tx_entry_type");
    }
}
