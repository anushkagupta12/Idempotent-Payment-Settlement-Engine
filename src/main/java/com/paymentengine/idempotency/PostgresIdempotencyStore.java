package com.paymentengine.idempotency;

import com.paymentengine.model.IdempotencyKeyRecord;
import com.paymentengine.model.IdempotencyStatus;
import com.paymentengine.repository.IdempotencyKeyRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * PostgreSQL is the single source of truth for idempotency. There is deliberately NO Redis copy: a
 * cache that can be flushed or expire is exactly how a duplicate payment gets through.
 *
 * Crash recovery: a claim carries a lease. If the owner dies, the row stays IN_PROGRESS but
 * locked_until passes and the next retry takes over (tryTakeOver is a row-level compare-and-set).
 * Takeover is safe because (1) the gateway calls are idempotent on payment id, (2) payment_transactions
 * has UNIQUE(idempotency_key), (3) ledger_entries has UNIQUE(transaction_id, entry_type), and
 * (4) settlement completes the key in the same transaction as the ledger.
 */
@Service
public class PostgresIdempotencyStore implements IdempotencyStore {

    private static final Logger log = LoggerFactory.getLogger(PostgresIdempotencyStore.class);
    private static final int MAX_ATTEMPTS = 3;

    private final IdempotencyKeyRepository repository;
    private final int leaseSeconds;
    private final int ttlSeconds;

    public PostgresIdempotencyStore(IdempotencyKeyRepository repository,
                                    @Value("${app.idempotency.lease-seconds:60}") int leaseSeconds,
                                    @Value("${app.idempotency.ttl-hours:24}") int ttlHours) {
        this.repository = repository;
        this.leaseSeconds = leaseSeconds;
        this.ttlSeconds = ttlHours * 3600;
    }

    @Override
    @Transactional
    public Claim begin(String key, String requestHash) {
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            if (repository.tryInsert(key, requestHash, leaseSeconds, ttlSeconds) == 1) {
                return new Claim(Outcome.OWNER, null);
            }
            IdempotencyKeyRecord existing = repository.findById(key).orElse(null);
            if (existing == null) {
                continue; // purged between the insert and the read; try to claim again
            }
            if (!existing.getRequestHash().equals(requestHash)) {
                throw new IdempotencyConflictException(key);
            }
            if (existing.getStatus() != IdempotencyStatus.IN_PROGRESS) {
                return new Claim(Outcome.REPLAY, existing.getResponsePayload());
            }
            return repository.tryTakeOver(key, leaseSeconds) == 1
                    ? new Claim(Outcome.OWNER, null)
                    : new Claim(Outcome.IN_PROGRESS, null);
        }
        return new Claim(Outcome.IN_PROGRESS, null);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void finish(String key, IdempotencyStatus status, String responsePayload) {
        IdempotencyKeyRecord record = repository.findById(key)
                .orElseThrow(() -> new IllegalStateException("Idempotency record vanished for a live request"));
        record.setStatus(status);
        record.setResponsePayload(responsePayload);
    }

    @Override
    public void releaseLease(String key) {
        try {
            repository.expireLease(key);
        } catch (RuntimeException e) {
            log.warn("Could not release idempotency lease; it will expire on its own", e);
        }
    }
}
