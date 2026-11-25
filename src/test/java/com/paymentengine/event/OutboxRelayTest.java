package com.paymentengine.event;

import com.paymentengine.model.OutboxEvent;
import com.paymentengine.repository.OutboxEventRepository;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Scenario (e): Kafka failing must never lose or mis-mark an event. */
class OutboxRelayTest {

    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
    private final OutboxEventRepository repo = mock(OutboxEventRepository.class);
    private final OutboxRelay relay = new OutboxRelay(repo, kafka);

    @Test
    void publishesAndMarksPublished() {
        OutboxEvent e = new OutboxEvent("p1", "PaymentCompleted", "{}");
        when(repo.lockNextBatch()).thenReturn(List.of(e));
        when(kafka.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

        relay.drain();

        verify(kafka).send(eq("payment-events"), eq("p1"), eq("{}"));
        assertThat(e.getPublishedAt()).isNotNull();
    }

    @Test
    void brokerDown_leavesEventUnpublished_andStopsToPreserveOrder() {
        OutboxEvent first = new OutboxEvent("p1", "PaymentCompleted", "{}");
        OutboxEvent second = new OutboxEvent("p2", "PaymentCompleted", "{}");
        when(repo.lockNextBatch()).thenReturn(List.of(first, second));
        when(kafka.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("broker down")));

        relay.drain(); // must not throw

        assertThat(first.getPublishedAt()).isNull();
        assertThat(second.getPublishedAt()).isNull();
        verify(kafka, times(1)).send(anyString(), anyString(), anyString());
    }
}
