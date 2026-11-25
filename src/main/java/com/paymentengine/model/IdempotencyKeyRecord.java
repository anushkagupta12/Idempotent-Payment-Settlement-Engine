package com.paymentengine.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Maps to {@code idempotency_keys}. This row IS the claim: it is created with
 * {@code INSERT ... ON CONFLICT DO NOTHING} (see IdempotencyKeyRepository), so Postgres decides who
 * owns a key. {@code lockedUntil} is a lease; an IN_PROGRESS row whose lease has expired may be
 * taken over by a retry (crash recovery). Terminal rows (COMPLETED/FAILED) are replayed until
 * {@code expiresAt}, then purged.
 */
@Entity
@Table(name = "idempotency_keys")
@Getter
@NoArgsConstructor
public class IdempotencyKeyRecord {

    @Id
    @Column(name = "idempotency_key")
    private String idempotencyKey;

    @Column(name = "request_hash", nullable = false)
    private String requestHash;

    @Setter
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private IdempotencyStatus status;

    @Setter
    @Column(name = "response_payload")
    private String responsePayload;

    @Column(name = "locked_until", nullable = false)
    private Instant lockedUntil;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;
}
