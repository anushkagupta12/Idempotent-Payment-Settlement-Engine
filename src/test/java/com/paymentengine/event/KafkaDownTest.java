package com.paymentengine.event;

import com.paymentengine.model.PaymentResponse;
import com.paymentengine.model.TransactionStatus;
import com.paymentengine.service.PaymentService;
import com.paymentengine.service.ReconciliationService;
import com.paymentengine.support.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

/** Scenario (e) end to end: the broker is unreachable, yet payments commit, are fast, and nothing is lost. */
@SpringBootTest(properties = {
        "app.lock.redisson.enabled=false",
        "app.background.enabled=true",
        "app.outbox.poll-ms=200",
        "app.kafka.create-topics=false",
        "spring.kafka.bootstrap-servers=localhost:1",       // nothing listens here
        "spring.kafka.producer.properties.max.block.ms=500",
        "spring.kafka.producer.properties.request.timeout.ms=500",
        "spring.kafka.producer.properties.delivery.timeout.ms=1000",
        "payment.gateway.simulated-failure-rate=0.0"
})
class KafkaDownTest extends PostgresIntegrationTest {

    @Autowired PaymentService service;
    @Autowired ReconciliationService reconciliation;

    @Test
    void brokerDown_paymentStillCommitsQuickly_andEventStaysQueued() throws Exception {
        long start = System.nanoTime();
        PaymentResponse r = service.processPayment("alice", "kd-1", "ACC-123", "ACC-456", 700);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(r.status()).isEqualTo(TransactionStatus.COMPLETED);
        assertThat(elapsedMs).as("request path never waits on Kafka").isLessThan(3_000);
        assertThat(balance("ACC-123")).isEqualTo(99_300);
        assertThat(reconciliation.reconcile().healthy()).isTrue();

        // Give the relay several poll cycles to try (and fail) against the dead broker.
        Thread.sleep(3_000);

        assertThat(count("outbox_events")).as("event not lost").isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE published_at IS NULL", Long.class))
                .as("still queued for when the broker returns").isEqualTo(1L);

        // A retry of the same request is still a clean replay.
        PaymentResponse replay = service.processPayment("alice", "kd-1", "ACC-123", "ACC-456", 700);
        assertThat(replay.replayed()).isTrue();
        assertThat(balance("ACC-123")).isEqualTo(99_300);
    }
}
