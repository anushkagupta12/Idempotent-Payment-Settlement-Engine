package com.paymentengine.service;

import com.paymentengine.event.PaymentEvents;
import com.paymentengine.idempotency.IdempotencyStore;
import com.paymentengine.model.IdempotencyStatus;
import com.paymentengine.model.OutboxEvent;
import com.paymentengine.model.PaymentResponse;
import com.paymentengine.model.PaymentTransaction;
import com.paymentengine.model.TransactionStatus;
import com.paymentengine.repository.OutboxEventRepository;
import com.paymentengine.repository.PaymentTransactionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Short, self-contained transactions around the payment row. Separate bean so each call goes through
 * the transactional proxy.
 */
@Service
public class PaymentOutcomeRecorder {

    private final PaymentTransactionRepository payments;
    private final OutboxEventRepository outbox;
    private final IdempotencyStore idempotency;

    public PaymentOutcomeRecorder(PaymentTransactionRepository payments, OutboxEventRepository outbox,
                                  IdempotencyStore idempotency) {
        this.payments = payments;
        this.outbox = outbox;
        this.idempotency = idempotency;
    }

    /** Returns the payment for this key, creating it (PROCESSING) on first use. Safe on takeover. */
    @Transactional
    public PaymentTransaction createOrLoad(String key, String src, String dst, long amountCents) {
        return payments.findByIdempotencyKey(key).orElseGet(() -> {
            PaymentTransaction p = new PaymentTransaction(src, dst, amountCents, key);
            p.transitionTo(TransactionStatus.PROCESSING);
            return payments.save(p);
        });
    }

    /**
     * Terminal FAILURE. Call ONLY when it is certain no money moved (gateway decline, insufficient
     * funds). Never for timeouts or infrastructure errors -- those are retryable, not failures.
     */
    @Transactional
    public PaymentResponse declined(UUID paymentId, String key, String reason) {
        PaymentTransaction p = payments.findById(paymentId)
                .orElseThrow(() -> new IllegalStateException("Unknown payment " + paymentId));

        if (p.getStatus() == TransactionStatus.FAILED) {
            return new PaymentResponse(paymentId.toString(), TransactionStatus.FAILED, p.getFailureReason(), false);
        }
        p.markFailed(reason); // throws if COMPLETED: a settled payment can never be flipped to FAILED

        PaymentResponse response = new PaymentResponse(paymentId.toString(), TransactionStatus.FAILED, reason, false);
        idempotency.finish(key, IdempotencyStatus.FAILED, response.serialize());
        outbox.save(new OutboxEvent(paymentId.toString(), "PaymentFailed", PaymentEvents.failed(p, reason)));
        return response;
    }
}
