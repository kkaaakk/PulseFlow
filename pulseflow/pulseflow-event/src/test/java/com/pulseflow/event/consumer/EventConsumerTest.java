package com.pulseflow.event.consumer;

import com.pulseflow.campaign.decision.DecisionEngine;
import com.pulseflow.event.service.EventPersistenceService;
import com.pulseflow.mapper.DataCompensationTaskMapper;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EventConsumerTest {

    /**
     * 验证 Kafka 解析保留显式 null 目标，不转换为零或移除字段。
     */
    @Test
    @DisplayName("Consumer JSON parser keeps a present targetId key with null value")
    @SuppressWarnings("unchecked")
    void parserPreservesPresentNullTargetId() throws Exception {
        EventConsumer consumer = new EventConsumer(null, null, null);
        Method parseEvent = EventConsumer.class.getDeclaredMethod("parseEvent", String.class);
        parseEvent.setAccessible(true);

        Map<String, Object> parsed = (Map<String, Object>) parseEvent.invoke(
                consumer,
                "{\"eventId\":\"evt-consumer-null-target\",\"targetId\":null}"
        );

        assertThat(parsed).containsKey("targetId");
        assertThat(parsed.get("targetId")).isNull();
    }

    @Test
    void decisionFailureUsesCanonicalEventAndAnOutboxFailurePropagates() {
        EventPersistenceService persistence = mock(EventPersistenceService.class);
        DecisionEngine decision = mock(DecisionEngine.class);
        DataCompensationTaskMapper compensation = mock(DataCompensationTaskMapper.class);
        var persisted = mock(EventPersistenceService.PersistResult.class);
        Map<String, Object> canonical = Map.of("eventId", "e1", "eventType", "ADD_CART", "userId", 9L);
        when(persistence.persist(anyMap())).thenReturn(persisted);
        when(persisted.isOk()).thenReturn(true);
        when(persisted.getContext()).thenReturn(canonical);
        doThrow(new IllegalStateException("decision unavailable")).when(decision).evaluate(canonical);
        EventConsumer consumer = new EventConsumer(persistence, compensation, decision);
        ConsumerRecord<String, String> record = new ConsumerRecord<>("pulseflow.raw.events", 0, 0,
                "e1", "{\"eventId\":\"e1\",\"eventType\":\"CLICK\"}");

        consumer.consume(record);
        verify(compensation).ensureEventReplayPending(eq("e1"), contains("ADD_CART"));

        var unavailable = new IllegalStateException("compensation store unavailable");
        when(compensation.ensureEventReplayPending(eq("e1"), anyString())).thenThrow(unavailable);
        assertThatThrownBy(() -> consumer.consume(record)).isSameAs(unavailable);
    }
}
