package com.paymentengine.repository;

import com.paymentengine.model.IdempotencyKeyRecord;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface IdempotencyKeyRepository extends JpaRepository<IdempotencyKeyRecord, String> {

    /** The atomic claim. Returns 1 if this caller created the row (and owns the key), 0 if it already exists. */
    @Transactional
    @Modifying
    @Query(value = """
            INSERT INTO idempotency_keys (idempotency_key, request_hash, status, locked_until, expires_at)
            VALUES (:key, :hash, 'IN_PROGRESS',
                    now() + :lease * interval '1 second',
                    now() + :ttl * interval '1 second')
            ON CONFLICT (idempotency_key) DO NOTHING
            """, nativeQuery = true)
    int tryInsert(@Param("key") String key, @Param("hash") String hash,
                  @Param("lease") int leaseSeconds, @Param("ttl") int ttlSeconds);

    /**
     * Crash recovery: take over an IN_PROGRESS claim whose lease expired. Row-level locking makes
     * this a compare-and-set -- of N concurrent takeovers, exactly one gets 1.
     */
    @Transactional
    @Modifying
    @Query(value = """
            UPDATE idempotency_keys
               SET locked_until = now() + :lease * interval '1 second'
             WHERE idempotency_key = :key AND status = 'IN_PROGRESS' AND locked_until < now()
            """, nativeQuery = true)
    int tryTakeOver(@Param("key") String key, @Param("lease") int leaseSeconds);

    /** Lets a client retry immediately after a transient failure instead of waiting for lease expiry. */
    @Transactional
    @Modifying
    @Query(value = """
            UPDATE idempotency_keys SET locked_until = now()
             WHERE idempotency_key = :key AND status = 'IN_PROGRESS'
            """, nativeQuery = true)
    int expireLease(@Param("key") String key);

    @Transactional
    @Modifying
    @Query(value = "DELETE FROM idempotency_keys WHERE expires_at < now() AND status <> 'IN_PROGRESS'",
            nativeQuery = true)
    int deleteExpired();
}
