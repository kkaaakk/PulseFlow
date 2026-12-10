package com.pulseflow.event.consumer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.pulseflow.campaign.decision.DecisionEngine;
import com.pulseflow.event.service.EventPersistenceService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Persist the canonical fact and hourly bucket, then evaluate the committed event.
 *
 * <p>Persistence and the marketing decision now share one failure contract: any failure
 * escapes the listener, the offset is not committed, and the container's error handler
 * redelivers the record. Redelivery is safe because persistence reloads the canonical
 * event from MySQL, marketing clicks have a unique source-event key, delivery tasks are
 * deduplicated by their stable business key, and delayed tasks are added idempotently.
 * The previous {@code EVENT_REPLAY} compensation table existed only to turn a decision
 * failure into an acknowledged message, so it is no longer needed.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EventConsumer {

    private final EventPersistenceService eventPersistenceService;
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
            log.error("Marketing decision failed for event {}; Kafka will redeliver", ctx.get("eventId"), e);
            throw e;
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
