package com.paymentengine.gateway;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Simulated provider. Decisions are remembered per paymentId so repeated calls return the same
 * answer, which is the idempotency contract a real provider would give us. In-memory only: a
 * restart forgets them (a real adapter would pass paymentId as the provider's idempotency key).
 */
@Component
public class SimulatedGatewayAdapter implements PaymentGatewayAdapter {

    private final double failureRate;
    private final ConcurrentHashMap<String, GatewayResult> decisions = new ConcurrentHashMap<>();

    public SimulatedGatewayAdapter(@Value("${payment.gateway.simulated-failure-rate:0.1}") double failureRate) {
        this.failureRate = failureRate;
    }

    @Override
    public GatewayResult authorize(String paymentId, long amountCents) {
        return decisions.computeIfAbsent(paymentId, id -> {
            sleepBriefly();
            if (ThreadLocalRandom.current().nextDouble() < failureRate) {
                return GatewayResult.failure("PROVIDER_DECLINED");
            }
            return GatewayResult.success("gw_" + id.substring(0, 8));
        });
    }

    @Override
    public void capture(String paymentId) {
        // no-op: a real provider would capture the prior authorization here
    }

    @Override
    public void voidAuthorization(String paymentId) {
        // no-op: a real provider would release the hold here
    }

    private static void sleepBriefly() {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextInt(5, 25));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
