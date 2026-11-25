package com.paymentengine.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/** Maps to {@code payment_transactions}. {@code @Version} guards concurrent status transitions. */
@Entity
@Table(name = "payment_transactions")
@Getter
@NoArgsConstructor
public class PaymentTransaction {

    @Id
    private UUID id;

    @Column(name = "source_account_id", nullable = false)
    private String sourceAccountId;

    @Column(name = "target_account_id", nullable = false)
    private String targetAccountId;

    @Column(name = "amount_cents", nullable = false)
    private long amountCents;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private TransactionStatus status;

    /** Nullable: set to NULL when the idempotency record is purged after its TTL. */
    @Column(name = "idempotency_key")
    private String idempotencyKey;

    @Column(name = "failure_reason")
    private String failureReason;

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public PaymentTransaction(String sourceAccountId, String targetAccountId, long amountCents, String idempotencyKey) {
        this.id = UUID.randomUUID();
        this.sourceAccountId = sourceAccountId;
        this.targetAccountId = targetAccountId;
        this.amountCents = amountCents;
        this.idempotencyKey = idempotencyKey;
        this.status = TransactionStatus.PENDING;
        this.createdAt = Instant.now();
        this.updatedAt = this.createdAt;
    }

    /** State-machine guard. Returns false (and changes nothing) for an illegal jump. */
    public boolean transitionTo(TransactionStatus target) {
        boolean legal = switch (this.status) {
            case PENDING -> target == TransactionStatus.PROCESSING || target == TransactionStatus.FAILED;
            case PROCESSING -> target == TransactionStatus.COMPLETED || target == TransactionStatus.FAILED;
            case COMPLETED, FAILED -> false;
        };
        if (legal) {
            this.status = target;
            this.updatedAt = Instant.now();
        }
        return legal;
    }

    /** Moves to FAILED with a reason; throws if the payment is already terminal. */
    public void markFailed(String reason) {
        if (!transitionTo(TransactionStatus.FAILED)) {
            throw new IllegalStateException("Cannot fail a payment in state " + status);
        }
        this.failureReason = reason;
    }
}
