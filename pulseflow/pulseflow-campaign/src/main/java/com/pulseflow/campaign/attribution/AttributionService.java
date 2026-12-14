package com.pulseflow.campaign.attribution;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.pulseflow.common.enums.AttributionTaskStatus;
import com.pulseflow.entity.AttributionRecord;
import com.pulseflow.entity.AttributionTask;
import com.pulseflow.entity.ClickEvent;
import com.pulseflow.entity.DeliveryTask;
import com.pulseflow.mapper.AttributionRecordMapper;
import com.pulseflow.mapper.AttributionTaskMapper;
import com.pulseflow.mapper.ClickEventMapper;
import com.pulseflow.mapper.DeliveryTaskMapper;
import com.pulseflow.mapper.UserEventMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/**
 * Last-touch click attribution scheduled entirely from MySQL.
 *
 * <p>A paid order persists one PENDING row in {@code attribution_task} inside the event
 * transaction. {@link AttributionTaskConsumer} scans due rows ({@code next_retry_at}) and
 * each task runs in its own short transaction. The row lock plus the PENDING-guarded
 * status update serialize concurrent instances, so a duplicated scan can never write two
 * attribution records for the same target event.</p>
 *
 * <p>There is no Redis queue, no Lua claim, no reconciliation and no cross-component
 * consistency window: MySQL is both the schedule and the result store.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AttributionService {

    private static final int GRACE_WINDOW_SECONDS = 300; // 5 minutes
    private static final int ATTRIBUTION_WINDOW_HOURS = 24;
    static final int MAX_RETRY_COUNT = 5;
    static final int BASE_RETRY_DELAY_SECONDS = 30;

    private final AttributionTaskMapper attributionTaskMapper;
    private final AttributionRecordMapper attributionRecordMapper;
    private final ClickEventMapper clickEventMapper;
    private final DeliveryTaskMapper deliveryTaskMapper;
    private final UserEventMapper userEventMapper;

    public enum ExecutionResult {
        MATCHED,
        EXPIRED,
        ALREADY_TERMINAL,
        NOT_DUE
    }

    /**
     * Called when a target event (like ORDER_PAID) arrives. The task is part of the event
     * transaction, so there is no after-commit publish and no consistency window.
     */
    @Transactional
    public void onTargetEvent(String targetEventId, Long userId, String targetEventType,
                              LocalDateTime targetEventTime) {
        String orderId = "ORDER_PAID".equals(targetEventType)
                ? userEventMapper.selectPaidOrderId(targetEventId, userId) : null;
        if (orderId != null
                && attributionTaskMapper.selectExistingOrderTarget(userId, orderId) != null) {
            log.info("Attribution task already exists for paid order: userId={}, orderId={}", userId, orderId);
            return;
        }
        LocalDateTime graceUntil = targetEventTime.plusSeconds(GRACE_WINDOW_SECONDS);

        try {
            attributionTaskMapper.insert(AttributionTask.builder()
                    .targetEventId(targetEventId)
                    .userId(userId)
                    .paidOrderId(orderId)
                    .targetEventType(targetEventType)
                    .targetEventTime(targetEventTime)
                    .status(AttributionTaskStatus.PENDING.name())
                    .graceUntil(graceUntil)
                    .nextRetryAt(graceUntil)
                    .build());
            log.info("Attribution task created: targetEventId={}, dueAt={}", targetEventId, graceUntil);
        } catch (DuplicateKeyException e) {
            // Kafka/http replay of the same event: the existing row already owns the
            // schedule, and a terminal row must never be revived.
            log.info("Attribution task already exists: targetEventId={}", targetEventId);
        }
    }

    /** Due PENDING tasks, oldest first. Rows are locked only when their turn is executed. */
    public List<String> findDueTargetEventIds(int limit) {
        return attributionTaskMapper.selectDueTargetEventIds(LocalDateTime.now(), limit);
    }

    /**
     * Execute one attribution match in a short transaction. A concurrent instance that
     * loses the row lock sees the terminal status and reports ALREADY_TERMINAL instead of
     * writing a second record.
     */
    @Transactional
    public ExecutionResult executeAttribution(String targetEventId) {
        AttributionTask task = attributionTaskMapper.selectTargetForUpdate(targetEventId);
        if (task == null) {
            // The row was deleted by retention cleanup between scan and execution.
            log.info("Attribution task disappeared before execution: targetEventId={}", targetEventId);
            return ExecutionResult.ALREADY_TERMINAL;
        }
        if (!AttributionTaskStatus.PENDING.name().equals(task.getStatus())) {
            return ExecutionResult.ALREADY_TERMINAL;
        }
        if (task.getNextRetryAt() != null && LocalDateTime.now().isBefore(task.getNextRetryAt())) {
            return ExecutionResult.NOT_DUE;
        }

        try {
            return match(task);
        } catch (RuntimeException e) {
            // Carry the observed round to recordFailure. A failure that reaches it after
            // the row has advanced is stale and must not consume another attempt.
            throw new AttributionExecutionFailure(targetEventId, retryCountOf(task), e);
        }
    }

    private ExecutionResult match(AttributionTask task) {
        String targetEventId = task.getTargetEventId();
        LocalDateTime windowStart = task.getTargetEventTime().minusHours(ATTRIBUTION_WINDOW_HOURS);
        ClickEvent lastClick = clickEventMapper.selectLastValid(task.getUserId(), windowStart,
                task.getTargetEventTime());

        if (lastClick == null || lastClick.getTaskId() == null) {
            markTaskExpired(task);
            log.info("No valid click for attribution: targetEventId={}", targetEventId);
            return ExecutionResult.EXPIRED;
        }

        DeliveryTask delivery = deliveryTaskMapper.selectById(lastClick.getTaskId());
        if (delivery == null || !Objects.equals(delivery.getUserId(), task.getUserId())) {
            markTaskExpired(task);
            log.info("Click task no longer resolves to this user: targetEventId={}", targetEventId);
            return ExecutionResult.EXPIRED;
        }

        try {
            attributionRecordMapper.insert(AttributionRecord.builder()
                    .clickEventId(lastClick.getId())
                    .targetEventId(targetEventId)
                    .userId(task.getUserId())
                    .campaignId(delivery.getCampaignId())
                    .taskId(lastClick.getTaskId())
                    .attributionModel("CLICK_LAST_TOUCH")
                    .attributionWindowHours(ATTRIBUTION_WINDOW_HOURS)
                    .creditedAt(LocalDateTime.now())
                    .build());
            markTaskMatched(task, lastClick.getTaskId());
            log.info("Attribution matched: targetEventId={}, campaignId={}, clickEventId={}",
                    targetEventId, delivery.getCampaignId(), lastClick.getId());
            return ExecutionResult.MATCHED;
        } catch (DuplicateKeyException e) {
            // The unique target-event key means a previous attempt already recorded the
            // result. Closing the task is the idempotent completion of that same outcome.
            markTaskMatched(task, lastClick.getTaskId());
            log.info("Attribution already recorded; task closed: targetEventId={}", targetEventId);
            return ExecutionResult.MATCHED;
        }
    }

    /**
     * Record a failed execution in its own transaction, after the business transaction
     * rolled back. The row is locked first so concurrent instances cannot both compute a
     * new attempt from the same snapshot:
     *
     * <ul>
     *   <li>a terminal row is never changed or reactivated;</li>
     *   <li>a row whose next retry is already scheduled (future {@code next_retry_at})
     *       means another instance recorded this round, so the duplicate is skipped;</li>
     *   <li>an observed round that no longer matches the row means the failure is stale
     *       and must not consume the new round's budget.</li>
     * </ul>
     *
     * <p>Backoff is 30, 60, 120 and 240 seconds for attempts 1-4; the fifth failure goes
     * straight to the terminal FAILED state, so no 480-second delay exists.</p>
     */
    @Transactional
    public void recordFailure(String targetEventId, Integer observedRetryCount, Exception failure) {
        AttributionTask current = attributionTaskMapper.selectTargetForUpdate(targetEventId);
        if (current == null || !AttributionTaskStatus.PENDING.name().equals(current.getStatus())) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        if (current.getNextRetryAt() != null && now.isBefore(current.getNextRetryAt())) {
            log.info("Duplicate failure already scheduled a retry: targetEventId={}, nextRetryAt={}",
                    targetEventId, current.getNextRetryAt());
            return;
        }
        int currentRetryCount = retryCountOf(current);
        if (observedRetryCount != null && observedRetryCount != currentRetryCount) {
            log.info("Late failure from an older round ignored: targetEventId={}, observedRound={}, "
                    + "currentRound={}", targetEventId, observedRetryCount, currentRetryCount);
            return;
        }

        int attempt = currentRetryCount + 1;
        boolean exhausted = attempt >= MAX_RETRY_COUNT;
        int delaySeconds = exhausted ? 0 : BASE_RETRY_DELAY_SECONDS << (attempt - 1);
        String error = failure.getClass().getSimpleName();
        LocalDateTime nextRetryAt = exhausted ? null : now.plusSeconds(delaySeconds);

        int updated = attributionTaskMapper.recordFailure(targetEventId,
                exhausted ? AttributionTaskStatus.FAILED.name() : AttributionTaskStatus.PENDING.name(),
                attempt, nextRetryAt, error);
        if (updated == 1) {
            log.warn("Attribution execution failed: targetEventId={}, retryCount={}, "
                            + "nextDelaySeconds={}, terminal={}, error={}",
                    targetEventId, attempt, delaySeconds, exhausted, error);
        }
    }

    private static int retryCountOf(AttributionTask task) {
        return task.getRetryCount() == null ? 0 : task.getRetryCount();
    }

    private void markTaskMatched(AttributionTask task, Long matchedTaskId) {
        int updated = attributionTaskMapper.update(null,
                new LambdaUpdateWrapper<AttributionTask>()
                        .eq(AttributionTask::getId, task.getId())
                        .eq(AttributionTask::getStatus, AttributionTaskStatus.PENDING.name())
                        .set(AttributionTask::getStatus, AttributionTaskStatus.MATCHED.name())
                        .set(AttributionTask::getMatchedTaskId, matchedTaskId)
                        .setSql("next_retry_at = NULL, last_error = NULL"));
        requireTaskUpdate(task, updated, AttributionTaskStatus.MATCHED);
    }

    private void markTaskExpired(AttributionTask task) {
        int updated = attributionTaskMapper.update(null,
                new LambdaUpdateWrapper<AttributionTask>()
                        .eq(AttributionTask::getId, task.getId())
                        .eq(AttributionTask::getStatus, AttributionTaskStatus.PENDING.name())
                        .set(AttributionTask::getStatus, AttributionTaskStatus.EXPIRED.name())
                        .setSql("next_retry_at = NULL, last_error = NULL"));
        requireTaskUpdate(task, updated, AttributionTaskStatus.EXPIRED);
    }

    private void requireTaskUpdate(AttributionTask task, int updated, AttributionTaskStatus expectedStatus) {
        if (updated != 1) {
            throw new IllegalStateException("Attribution task status was not updated: targetEventId="
                    + task.getTargetEventId() + ", expectedStatus=" + expectedStatus);
        }
    }

    /**
     * Execution failure carrying the retry round observed under the row lock. The consumer
     * passes it to {@link #recordFailure}, which uses it to reject stale failures.
     */
    public static class AttributionExecutionFailure extends RuntimeException {
        private final int observedRetryCount;

        public AttributionExecutionFailure(String targetEventId, int observedRetryCount, Throwable cause) {
            super("Attribution execution failed: " + targetEventId, cause);
            this.observedRetryCount = observedRetryCount;
        }

        public int getObservedRetryCount() {
            return observedRetryCount;
        }
    }
}
