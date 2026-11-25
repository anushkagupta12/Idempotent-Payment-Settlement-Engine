package com.paymentengine.service;

import com.paymentengine.repository.IdempotencyKeyRepository;
import com.paymentengine.repository.OutboxEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/** Purges expired terminal idempotency records and old published outbox rows. */
@Component
@ConditionalOnProperty(name = "app.background.enabled", havingValue = "true", matchIfMissing = true)
public class MaintenanceJobs {

    private static final Logger log = LoggerFactory.getLogger(MaintenanceJobs.class);

    private final IdempotencyKeyRepository idempotencyKeys;
    private final OutboxEventRepository outbox;

    public MaintenanceJobs(IdempotencyKeyRepository idempotencyKeys, OutboxEventRepository outbox) {
        this.idempotencyKeys = idempotencyKeys;
        this.outbox = outbox;
    }

    @Scheduled(fixedDelay = 600_000, initialDelay = 60_000)
    public void purge() {
        try {
            int keys = idempotencyKeys.deleteExpired();
            int events = outbox.deletePublishedBefore(Instant.now().minus(Duration.ofDays(7)));
            if (keys > 0 || events > 0) {
                log.info("Purged {} expired idempotency keys and {} published outbox rows", keys, events);
            }
        } catch (RuntimeException e) {
            log.warn("Maintenance purge failed; will retry next cycle", e);
        }
    }
}
