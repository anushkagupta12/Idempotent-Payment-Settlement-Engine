package com.paymentengine.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * Maps to {@code accounts}. {@code @Version} turns every UPDATE into
 * {@code UPDATE ... WHERE id=? AND version=?}; a concurrent change makes Hibernate throw an
 * optimistic-lock failure, which SettlementExecutor's @Retryable handles. The
 * {@code CHECK (balance_cents >= 0)} constraint in the schema is the last-resort backstop.
 */
@Entity
@Table(name = "accounts")
@Getter
@NoArgsConstructor
public class Account {

    @Id
    @Column(name = "id")
    private String id;

    @Column(name = "owner", nullable = false)
    private String owner;

    @Column(name = "balance_cents", nullable = false)
    private long balanceCents;

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    public Account(String id, String owner, long balanceCents) {
        this.id = id;
        this.owner = owner;
        this.balanceCents = balanceCents;
        this.createdAt = Instant.now();
    }

    public void debit(long amountCents) {
        if (amountCents <= 0) throw new IllegalArgumentException("amount must be positive");
        if (this.balanceCents < amountCents) {
            throw new IllegalStateException("Insufficient funds");
        }
        this.balanceCents -= amountCents;
    }

    public void credit(long amountCents) {
        if (amountCents <= 0) throw new IllegalArgumentException("amount must be positive");
        this.balanceCents += amountCents;
    }
}
