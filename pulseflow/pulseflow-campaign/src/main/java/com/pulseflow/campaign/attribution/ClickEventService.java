package com.pulseflow.campaign.attribution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulseflow.entity.ClickEvent;
import com.pulseflow.entity.DeliveryTask;
import com.pulseflow.entity.UserEvent;
import com.pulseflow.mapper.ClickEventMapper;
import com.pulseflow.mapper.DeliveryTaskMapper;
import com.pulseflow.mapper.UserEventMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.Set;

/**
 * Promotes canonical, authenticated behavior events into validated marketing facts.
 *
 * <p>The association between a client payload and a delivery task is proven by
 * server-side provenance: only a trusted upstream holding the event-source token can
 * produce {@code marketingTrusted=1}, and that upstream is responsible for deriving the
 * real userId/taskId from its own session and transaction context. On top of that proof
 * this service still requires an integral positive taskId, an existing task owned by the
 * same user, a deliverable (not terminally failed/cancelled) task, and a bounded source
 * label. A client cannot mint a marketing click by guessing a taskId.</p>
 *
 * <p>Click validity deliberately does not depend on send-state visibility. A send receipt
 * and the click can become visible in different orders; waiting for {@code SENT} created a
 * second state machine ({@code PENDING} + compensation). Database failures now escape this
 * transaction so Kafka redelivers the event and MySQL rolls back every write.</p>
 */
@Service
@RequiredArgsConstructor
public class ClickEventService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> UNDELIVERABLE_STATUSES = Set.of("CANCELLED", "FAILED");

    private final ClickEventMapper clickEventMapper;
    private final UserEventMapper userEventMapper;
    private final DeliveryTaskMapper deliveryTaskMapper;

    public enum Result { ORDINARY, VALID, REJECTED }

    /** Joins the event transaction; exceptions escape to roll back every MySQL write. */
    @Transactional(rollbackFor = Exception.class)
    public Result recordClick(UserEvent event) {
        if (!"CLICK".equals(event.getEventType())) return Result.ORDINARY;
        if ("VALID".equals(event.getMarketingClickStatus())) return Result.VALID;
        if ("REJECTED".equals(event.getMarketingClickStatus())) return Result.REJECTED;

        JsonNode properties;
        try {
            properties = JSON.readTree(event.getProperties() == null ? "{}" : event.getProperties());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return reject(event, "INVALID_PROPERTIES");
        }
        if (properties == null || !properties.isObject()) return reject(event, "INVALID_PROPERTIES");
        if (!properties.has("taskId")) return Result.ORDINARY;
        JsonNode taskId = properties.get("taskId");
        if (!taskId.isIntegralNumber() || !taskId.canConvertToLong() || taskId.longValue() <= 0) {
            return reject(event, "INVALID_TASK_ID");
        }
        if (!Integer.valueOf(1).equals(event.getMarketingTrusted())) return reject(event, "UNTRUSTED_SOURCE");
        JsonNode source = properties.get("clickSource");
        if (source != null && (!source.isTextual() || source.textValue().isBlank()
                || source.textValue().length() > 64)) return reject(event, "INVALID_CLICK_SOURCE");

        DeliveryTask task = deliveryTaskMapper.selectById(taskId.longValue());
        if (task == null) return reject(event, "TASK_NOT_FOUND");
        if (!Objects.equals(task.getUserId(), event.getUserId())) return reject(event, "TASK_USER_MISMATCH");
        // Only terminal states that can never deliver again prove the click impossible.
        // Transient PENDING/PROCESSING/WAIT_RETRY states are not a validity gate.
        if (UNDELIVERABLE_STATUSES.contains(task.getStatus())) return reject(event, "TASK_NOT_SENT");

        clickEventMapper.insertCanonical(ClickEvent.builder()
                .sourceEventId(event.getEventId()).userId(event.getUserId()).taskId(task.getId())
                .clickTime(event.getEffectiveEventTime())
                .clickSource(source == null ? task.getChannel() : source.textValue())
                .properties(event.getProperties()).build());
        update(event, "VALID", null);
        return Result.VALID;
    }

    private Result reject(UserEvent event, String reason) {
        update(event, "REJECTED", reason);
        return Result.REJECTED;
    }

    private void update(UserEvent event, String status, String reason) {
        userEventMapper.updateMarketingClick(event.getEventId(), status, reason);
        event.setMarketingClickStatus(status);
        event.setMarketingClickReason(reason);
    }
}
