package com.paymentengine.gateway;

/**
 * Two-phase gateway port. Every method MUST be idempotent on {@code paymentId}: the engine may call
 * it again after a crash or lease takeover. Authorization is requested BEFORE the ledger is touched
 * and captured only AFTER the ledger commit, so a failed settlement never leaves a captured charge.
 */
public interface PaymentGatewayAdapter {

    GatewayResult authorize(String paymentId, long amountCents);

    void capture(String paymentId);

    void voidAuthorization(String paymentId);

    record GatewayResult(boolean success, String providerReference, String failureReason) {
        public static GatewayResult success(String ref) { return new GatewayResult(true, ref, null); }
        public static GatewayResult failure(String reason) { return new GatewayResult(false, null, reason); }
    }
}
