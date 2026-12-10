package com.pulseflow.event.consumer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.pulseflow.campaign.decision.DecisionEngine;
import com.pulseflow.event.service.EventPersistenceService;
import com.pulseflow.mapper.DataCompensationTaskMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * Persist the canonical fact and hourly bucket, then evaluate the committed event.
 *
 * <p>The two phases intentionally have different failure contracts. A persistence failure
 * escapes to Kafka because the event itself must not be lost. A decision failure is
 * written to the MySQL compensation table, after which the listener returns and Kafka can
 * commit the offset, so one failing decision cannot block the partition. If that
 * compensation write also fails, the exception escapes and Kafka redelivers the record.
 * Redelivery is safe: persistence reloads the canonical event and skips the metric
 * accumulation, while clicks, delivery tasks and delayed tasks are idempotent.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EventConsumer {

    private final EventPersistenceService eventPersistenceService;
    private final DataCompensationTaskMapper compensationTaskMapper;
    private final DecisionEngine decisionEngine;

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule());

    @KafkaListener(topics = "pulseflow.raw.events", groupId = "pulseflow-event-group",
            concurrency = "4")
    public void consume(ConsumerRecord<String, String> record) {
        String eventJson = record.value();
        Map<String, Object> rawEventMap = parseEvent(eventJson);
        String eventId = (String) rawEventMap.get("eventId");

        log.info("Consuming event: eventId={}, offset={}", eventId, record.offset());

        EventPersistenceService.PersistResult persisted = eventPersistenceService.persist(rawEventMap);
        Map<String, Object> ctx = persisted.context();
        try {
            decisionEngine.evaluate(ctx);
        } catch (Exception e) {
            String canonicalEventId = (String) ctx.get("eventId");
            log.error("Marketing decision failed for event {}; recording compensation", canonicalEventId, e);
            // Durable retry outside the partition. A write failure propagates to Kafka so
            // the committed event is redelivered rather than silently missing its decision.
            compensationTaskMapper.ensurePending(canonicalEventId, LocalDateTime.now().withNano(0));
        }
    }

    /**
     * 反序列化 Kafka 事件上下文；解析失败包装为 RuntimeException 向外传播，使消息不被当作成功消费。
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> parseEvent(String json) {
        try {
            return OBJECT_MAPPER.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse event JSON", e);
        }
    }
}
