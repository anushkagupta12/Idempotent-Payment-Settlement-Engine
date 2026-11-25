package com.paymentengine.event;

import com.paymentengine.model.OutboxEvent;
import com.paymentengine.repository.OutboxEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Relays outbox rows to Kafka. Delivery is AT-LEAST-ONCE: if the app dies after Kafka acks but before
 * the row is marked published, the event is sent again, so consumers must dedupe on the payment id /
 * event id. Rows are claimed with FOR UPDATE SKIP LOCKED so multiple instances can run this safely.
 * A broker outage just leaves rows unpublished; nothing is lost and no request thread is blocked.
 */
@Component
@ConditionalOnProperty(name = "app.background.enabled", havingValue = "true", matchIfMissing = true)
public class OutboxRelay {

    static final String TOPIC = "payment-events";
    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxEventRepository repository;
    private final KafkaTemplate<String, String> kafka;

    public OutboxRelay(OutboxEventRepository repository, KafkaTemplate<String, String> kafka) {
        this.repository = repository;
        this.kafka = kafka;
    }

    @Scheduled(fixedDelayString = "${app.outbox.poll-ms:500}")
    @Transactional
    public void drain() {
        List<OutboxEvent> batch = repository.lockNextBatch();
        for (OutboxEvent event : batch) {
            try {
                // Key by payment id: per-payment ordering within a partition.
                kafka.send(TOPIC, event.getAggregateId(), event.getPayload()).get(5, TimeUnit.SECONDS);
                event.markPublished();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.warn("Outbox publish failed for event {} ({}); will retry", event.getId(), event.getEventType(), e);
                return; // stop at the first failure to preserve ordering
            }
        }
    }
}
