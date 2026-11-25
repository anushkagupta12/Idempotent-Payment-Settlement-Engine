package com.paymentengine.repository;

import com.paymentengine.model.LedgerEntry;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.UUID;

public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, UUID> {

    /** Sum of CREDITs minus sum of DEBITs over the whole ledger. Must be 0. */
    @Query("""
            SELECT COALESCE(SUM(CASE WHEN e.entryType = com.paymentengine.model.EntryType.CREDIT
                                     THEN e.amountCents ELSE -e.amountCents END), 0)
            FROM LedgerEntry e
            """)
    long netLedgerBalance();

    /** Transactions whose debits and credits don't cancel. A global net of 0 can hide these. */
    @Query(value = """
            SELECT transaction_id FROM ledger_entries
             GROUP BY transaction_id
            HAVING SUM(CASE WHEN entry_type = 'CREDIT' THEN amount_cents ELSE -amount_cents END) <> 0
            """, nativeQuery = true)
    List<UUID> findUnbalancedTransactionIds();
}
