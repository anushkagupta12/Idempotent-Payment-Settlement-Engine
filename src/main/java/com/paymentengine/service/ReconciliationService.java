package com.paymentengine.service;

import com.paymentengine.repository.LedgerEntryRepository;
import com.paymentengine.repository.PaymentTransactionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * Invariant checks. A global net of 0 is necessary but not sufficient (a wrong amount on one pair
 * can be offset elsewhere), so this also checks per-transaction balance and ledger/payment agreement.
 */
@Service
public class ReconciliationService {

    public record Report(long netLedgerBalance, List<UUID> unbalancedTransactions,
                         List<UUID> completedWithoutLedger) {
        public boolean healthy() {
            return netLedgerBalance == 0 && unbalancedTransactions.isEmpty() && completedWithoutLedger.isEmpty();
        }
    }

    private final LedgerEntryRepository ledger;
    private final PaymentTransactionRepository payments;

    public ReconciliationService(LedgerEntryRepository ledger, PaymentTransactionRepository payments) {
        this.ledger = ledger;
        this.payments = payments;
    }

    @Transactional(readOnly = true)
    public Report reconcile() {
        return new Report(ledger.netLedgerBalance(), ledger.findUnbalancedTransactionIds(),
                payments.findCompletedWithoutLedger());
    }
}
