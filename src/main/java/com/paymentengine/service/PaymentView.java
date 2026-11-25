package com.paymentengine.service;

import com.paymentengine.model.PaymentTransaction;
import com.paymentengine.model.TransactionStatus;

import java.time.Instant;

/** What the API exposes about a payment. Deliberately omits idempotency key and internal columns. */
public record PaymentView(
        String id,
        String sourceAccountId,
        String targetAccountId,
        long amountCents,
        TransactionStatus status,
        String failureReason,
        Instant createdAt,
        Instant updatedAt) {

    public static PaymentView from(PaymentTransaction p) {
        return new PaymentView(p.getId().toString(), p.getSourceAccountId(), p.getTargetAccountId(),
                p.getAmountCents(), p.getStatus(), p.getFailureReason(), p.getCreatedAt(), p.getUpdatedAt());
    }
}
