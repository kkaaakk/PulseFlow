package com.pulseflow.event.consumer;

import com.pulseflow.campaign.decision.DecisionEngine;
import com.pulseflow.entity.UserEvent;
import com.pulseflow.event.service.EventPersistenceService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.*;

class EventConsumerTest {

    /**
     * 验证 Kafka 解析保留显式 null 目标，不转换为零或移除字段。
     */
    @Test
    @DisplayName("Consumer JSON parser keeps a present targetId key with null value")
    @SuppressWarnings("unchecked")
    void parserPreservesPresentNullTargetId() throws Exception {
        EventConsumer consumer = new EventConsumer(null, null);
        Method parseEvent = EventConsumer.class.getDeclaredMethod("parseEvent", String.class);
        parseEvent.setAccessible(true);

        Map<String, Object> parsed = (Map<String, Object>) parseEvent.invoke(
                consumer,
                "{\"eventId\":\"evt-consumer-null-target\",\"targetId\":null}"
        );

        assertThat(parsed).containsKey("targetId");
        assertThat(parsed.get("targetId")).isNull();
    }

    /**
     * 决策失败必须作为消费失败抛给 Kafka 容器；不再写入独立的补偿表。
     */
    @Test
    @DisplayName("decision failure escapes the listener so Kafka redelivers the record")
    void decisionFailurePropagatesToKafka() {
        EventPersistenceService persistence = mock(EventPersistenceService.class);
        DecisionEngine decision = mock(DecisionEngine.class);
        Map<String, Object> canonical = Map.of("eventId", "e1", "eventType", "ADD_CART", "userId", 9L);
        when(persistence.persist(anyMap())).thenReturn(new EventPersistenceService.PersistResult(
                UserEvent.builder().eventId("e1").userId(9L).eventType("ADD_CART")
                        .effectiveEventTime(LocalDateTime.now()).build(), canonical));
        doThrow(new IllegalStateException("decision unavailable")).when(decision).evaluate(canonical);
        EventConsumer consumer = new EventConsumer(persistence, decision);
        ConsumerRecord<String, String> record = new ConsumerRecord<>("pulseflow.raw.events", 0, 0,
                "e1", "{\"eventId\":\"e1\",\"eventType\":\"ADD_CART\"}");

        assertThatThrownBy(() -> consumer.consume(record))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("decision unavailable");
        verify(decision).evaluate(canonical);
    }

    /**
     * 持久化阶段失败同样直接传播，offset 不提交。
     */
    @Test
    @DisplayName("persistence failure escapes without evaluating the decision")
    void persistenceFailureSkipsDecision() {
        EventPersistenceService persistence = mock(EventPersistenceService.class);
        DecisionEngine decision = mock(DecisionEngine.class);
        when(persistence.persist(anyMap())).thenThrow(new IllegalStateException("db unavailable"));
        EventConsumer consumer = new EventConsumer(persistence, decision);

        assertThatThrownBy(() -> consumer.consume(new ConsumerRecord<>(
                "pulseflow.raw.events", 0, 0, "e2", "{\"eventId\":\"e2\"}")))
                .isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(decision);
    }
}
