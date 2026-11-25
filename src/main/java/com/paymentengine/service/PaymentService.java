package com.paymentengine.service;

import com.paymentengine.gateway.PaymentGatewayAdapter;
import com.paymentengine.idempotency.IdempotencyInProgressException;
import com.paymentengine.idempotency.IdempotencyStore;
import com.paymentengine.ledger.AccountAccessDeniedException;
import com.paymentengine.ledger.AccountNotFoundException;
import com.paymentengine.ledger.InsufficientFundsException;
import com.paymentengine.ledger.Ledger;
import com.paymentengine.model.Account;
import com.paymentengine.model.PaymentResponse;
import com.paymentengine.model.PaymentTransaction;
import com.paymentengine.repository.AccountRepository;
import com.paymentengine.repository.PaymentTransactionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

/**
 * Orchestrates one payment. Deliberately NOT @Transactional: it spans a gateway call and distributed
 * locks, and a DB transaction must never stay open across those. Each step that touches the database
 * is its own short transaction in a collaborator.
 *
 * Outcome rules (the heart of the exactly-once story):
 *   - Money moved      -> settle() committed ledger + payment + idempotency + outbox atomically.
 *   - Certain no-money -> declined(): terminal FAILED, replayed on retry.
 *   - Anything unknown -> NO terminal record; release the lease, surface a retryable error. The retry
 *                         re-enters with the same key and the same payment row.
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final IdempotencyStore idempotency;
    private final Ledger ledger;
    private final PaymentGatewayAdapter gateway;
    private final PaymentOutcomeRecorder recorder;
    private final AccountRepository accounts;
    private final PaymentTransactionRepository payments;

    public PaymentService(IdempotencyStore idempotency, Ledger ledger, PaymentGatewayAdapter gateway,
                          PaymentOutcomeRecorder recorder, AccountRepository accounts,
                          PaymentTransactionRepository payments) {
        this.idempotency = idempotency;
        this.ledger = ledger;
        this.gateway = gateway;
        this.recorder = recorder;
        this.accounts = accounts;
        this.payments = payments;
    }

    public PaymentResponse processPayment(String principal, String clientKey, String src, String dst, long amountCents) {
        if (clientKey == null || clientKey.isBlank() || clientKey.length() > 128) {
            throw new IllegalArgumentException("Idempotency-Key must be 1-128 characters");
        }
        if (src.equals(dst)) {
            throw new IllegalArgumentException("Source and target accounts must differ");
        }
        if (amountCents <= 0) {
            throw new IllegalArgumentException("Amount must be positive");
        }

        Account source = accounts.findById(src).orElseThrow(() -> new AccountNotFoundException(src));
        if (!source.getOwner().equals(principal)) {
            throw new AccountAccessDeniedException(src);
        }
        if (!accounts.existsById(dst)) {
            throw new AccountNotFoundException(dst);
        }

        // Scoped by principal so one caller can never replay or block another caller's key.
        String key = principal + ":" + clientKey;
        IdempotencyStore.Claim claim = idempotency.begin(key, hashRequest(src, dst, amountCents));

        switch (claim.outcome()) {
            case REPLAY -> {
                return PaymentResponse.deserializeAsReplay(claim.payload());
            }
            case IN_PROGRESS -> throw new IdempotencyInProgressException(key);
            case OWNER -> { /* fall through and execute */ }
        }

        try {
            PaymentTransaction payment = createOrLoadPayment(key, src, dst, amountCents);
            String paymentId = payment.getId().toString();

            // Authorize first, capture only after the ledger commits.
            PaymentGatewayAdapter.GatewayResult auth = gateway.authorize(paymentId, amountCents);
            if (!auth.success()) {
                return recorder.declined(payment.getId(), key, "GATEWAY_DECLINED: " + auth.failureReason());
            }

            PaymentResponse response;
            try {
                response = ledger.transfer(payment.getId(), key, src, dst);
            } catch (InsufficientFundsException e) {
                voidQuietly(paymentId);
                return recorder.declined(payment.getId(), key, "INSUFFICIENT_FUNDS");
            }

            captureQuietly(paymentId);
            return response;

        } catch (RuntimeException e) {
            // Lock timeout, Redis/DB/gateway outage, retry exhaustion...: the outcome is NOT a business
            // failure, so record nothing terminal. Free the key for an immediate retry and rethrow.
            idempotency.releaseLease(key);
            throw e;
        }
    }

    public Optional<PaymentView> getPayment(String id, String principal, boolean admin) {
        UUID uuid;
        try {
            uuid = UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        return payments.findById(uuid)
                .filter(p -> admin || owns(principal, p.getSourceAccountId()) || owns(principal, p.getTargetAccountId()))
                .map(PaymentView::from);
    }

    private boolean owns(String principal, String accountId) {
        return accounts.findById(accountId).map(a -> a.getOwner().equals(principal)).orElse(false);
    }

    private PaymentTransaction createOrLoadPayment(String key, String src, String dst, long amountCents) {
        try {
            return recorder.createOrLoad(key, src, dst, amountCents);
        } catch (DataIntegrityViolationException e) {
            // Lost a race with a concurrent takeover on UNIQUE(idempotency_key): load the winner's row.
            return recorder.createOrLoad(key, src, dst, amountCents);
        }
    }

    private void captureQuietly(String paymentId) {
        try {
            gateway.capture(paymentId);
        } catch (RuntimeException e) {
            // The ledger already committed. A real system needs a capture-reconciliation job for these.
            log.error("Capture failed AFTER settlement for payment {}; requires reconciliation", paymentId, e);
        }
    }

    private void voidQuietly(String paymentId) {
        try {
            gateway.voidAuthorization(paymentId);
        } catch (RuntimeException e) {
            log.error("Void failed for payment {}; authorization hold may need manual release", paymentId, e);
        }
    }

    static String hashRequest(String src, String dst, long amountCents) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String raw = src + ":" + dst + ":" + amountCents;
            return HexFormat.of().formatHex(digest.digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
