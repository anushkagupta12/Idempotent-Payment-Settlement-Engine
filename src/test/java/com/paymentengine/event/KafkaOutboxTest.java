package com.paymentengine.event;

import com.paymentengine.service.PaymentService;
import com.paymentengine.support.PostgresIntegrationTest;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Real Kafka broker + the real OutboxRelay: committed payments end up on the topic. */
@SpringBootTest(properties = {
        "app.lock.redisson.enabled=false",
        "app.background.enabled=true",
        "app.outbox.poll-ms=200",
        "app.kafka.create-topics=true",
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "payment.gateway.simulated-failure-rate=0.0"
})
@EmbeddedKafka(partitions = 3, topics = "payment-events")
class KafkaOutboxTest extends PostgresIntegrationTest {

    @Autowired PaymentService service;
    @Autowired EmbeddedKafkaBroker broker;

    @Test
    void committedPayment_isRelayedToKafka_andMarkedPublished() {
        var response = service.processPayment("alice", "kafka-1", "ACC-123", "ACC-456", 1200);

        await().atMost(15, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM outbox_events WHERE published_at IS NOT NULL", Long.class))
                        .isEqualTo(1L));

        Map<String, Object> props = KafkaTestUtils.consumerProps("verify-group", "true", broker);
        props.put("auto.offset.reset", "earliest");
        try (Consumer<String, String> consumer = new DefaultKafkaConsumerFactory<>(
                props, new StringDeserializer(), new StringDeserializer()).createConsumer()) {
            broker.consumeFromAnEmbeddedTopic(consumer, "payment-events");
            // The broker and topic are shared with the other test in this class, so select by key
            // (the payment id) instead of assuming the topic holds exactly one record.
            ConsumerRecord<String, String> record = null;
            long deadline = System.currentTimeMillis() + 10_000;
            while (record == null && System.currentTimeMillis() < deadline) {
                for (ConsumerRecord<String, String> r : KafkaTestUtils.getRecords(consumer, Duration.ofSeconds(2))) {
                    if (response.transactionId().equals(r.key())) {
                        record = r;
                    }
                }
            }
            assertThat(record).as("event for payment %s on topic", response.transactionId()).isNotNull();

            assertThat(record.key()).isEqualTo(response.transactionId());
            assertThat(record.value()).contains("\"eventType\":\"PaymentCompleted\"")
                    .contains(response.transactionId()).contains("\"amountCents\":1200");
        }
    }

    @Test
    void failedPayment_alsoEmitsAnEvent() {
        service.processPayment("bob", "kafka-2", "ACC-456", "ACC-123", 9_999_999);

        await().atMost(15, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM outbox_events WHERE event_type = 'PaymentFailed' AND published_at IS NOT NULL",
                        Long.class)).isEqualTo(1L));
    }
}
