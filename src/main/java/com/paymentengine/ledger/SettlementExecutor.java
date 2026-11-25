package com.paymentengine.ledger;

import com.paymentengine.event.PaymentEvents;
import com.paymentengine.idempotency.IdempotencyStore;
import com.paymentengine.model.Account;
import com.paymentengine.model.EntryType;
import com.paymentengine.model.IdempotencyStatus;
import com.paymentengine.model.LedgerEntry;
import com.paymentengine.model.OutboxEvent;
import com.paymentengine.model.PaymentResponse;
import com.paymentengine.model.PaymentTransaction;
import com.paymentengine.model.TransactionStatus;
import com.paymentengine.repository.AccountRepository;
import com.paymentengine.repository.LedgerEntryRepository;
import com.paymentengine.repository.OutboxEventRepository;
import com.paymentengine.repository.PaymentTransactionRepository;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.retry.annotation.Backoff;
import org.springframework.retry.annotation.Retryable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * The single transactional unit of work. Separate bean from LockingLedger so the @Retryable and
 * @Transactional proxies are crossed (no self-invocation). Advisor order: Retry (order
 * LOWEST_PRECEDENCE-1) wraps Transaction (LOWEST_PRECEDENCE), so every retry attempt is a FRESH
 * transaction that re-reads the rows.
 *
 * Everything below commits or rolls back together: balances, both ledger entries, payment status,
 * the idempotency record, and the outbox event.
 */
@Service
public class SettlementExecutor {

    private final AccountRepository accounts;
    private final LedgerEntryRepository ledger;
    private final PaymentTransactionRepository payments;
    private final OutboxEventRepository outbox;
    private final IdempotencyStore idempotency;

    public SettlementExecutor(AccountRepository accounts, LedgerEntryRepository ledger,
                              PaymentTransactionRepository payments, OutboxEventRepository outbox,
                              IdempotencyStore idempotency) {
        this.accounts = accounts;
        this.ledger = ledger;
        this.payments = payments;
        this.outbox = outbox;
        this.idempotency = idempotency;
    }

    @Transactional
    @Retryable(
            retryFor = {OptimisticLockingFailureException.class, PessimisticLockingFailureException.class},
            maxAttempts = 20,
            backoff = @Backoff(delay = 10, maxDelay = 100, multiplier = 1.5, random = true))
    public PaymentResponse settle(UUID paymentId, String idempotencyKey) {
        PaymentTransaction payment = payments.findById(paymentId)
                .orElseThrow(() -> new IllegalStateException("Unknown payment " + paymentId));

        if (payment.getStatus() == TransactionStatus.COMPLETED) {
            // A concurrent/previous attempt already settled it; never post twice.
            return new PaymentResponse(paymentId.toString(), TransactionStatus.COMPLETED, null, false);
        }
        if (payment.getStatus() != TransactionStatus.PROCESSING) {
            throw new IllegalStateException("Payment " + paymentId + " is " + payment.getStatus());
        }

        long amount = payment.getAmountCents();
        Account source = accounts.findById(payment.getSourceAccountId())
                .orElseThrow(() -> new AccountNotFoundException(payment.getSourceAccountId()));
        Account target = accounts.findById(payment.getTargetAccountId())
                .orElseThrow(() -> new AccountNotFoundException(payment.getTargetAccountId()));

        if (source.getBalanceCents() < amount) {
            throw new InsufficientFundsException(source.getId(), amount, source.getBalanceCents());
        }

        // Dirty checking emits UPDATE ... WHERE id=? AND version=? for both rows at commit.
        source.debit(amount);
        target.credit(amount);

        ledger.save(new LedgerEntry(paymentId, source.getId(), EntryType.DEBIT, amount));
        ledger.save(new LedgerEntry(paymentId, target.getId(), EntryType.CREDIT, amount));

        if (!payment.transitionTo(TransactionStatus.COMPLETED)) {
            throw new IllegalStateException("Illegal transition to COMPLETED from " + payment.getStatus());
        }

        PaymentResponse response = new PaymentResponse(paymentId.toString(), TransactionStatus.COMPLETED, null, false);
        idempotency.finish(idempotencyKey, IdempotencyStatus.COMPLETED, response.serialize());
        outbox.save(new OutboxEvent(paymentId.toString(), "PaymentCompleted", PaymentEvents.completed(payment)));
        return response;
    }
}
