package com.paymentengine.repository;

import com.paymentengine.model.PaymentTransaction;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PaymentTransactionRepository extends JpaRepository<PaymentTransaction, UUID> {

    Optional<PaymentTransaction> findByIdempotencyKey(String idempotencyKey);

    /** COMPLETED payments with no ledger rows: money state and ledger disagree. */
    @Query(value = """
            SELECT p.id FROM payment_transactions p
             WHERE p.status = 'COMPLETED'
               AND NOT EXISTS (SELECT 1 FROM ledger_entries l WHERE l.transaction_id = p.id)
            """, nativeQuery = true)
    List<UUID> findCompletedWithoutLedger();
}
