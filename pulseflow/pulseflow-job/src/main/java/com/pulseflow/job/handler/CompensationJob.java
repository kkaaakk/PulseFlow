package com.pulseflow.job.handler;

import com.pulseflow.campaign.decision.DecisionEngine;
import com.pulseflow.common.enums.CompensationStatus;
import com.pulseflow.entity.DataCompensationTask;
import com.pulseflow.event.service.EventPersistenceService;
import com.pulseflow.job.service.CompensationClaimService;
import com.pulseflow.mapper.DataCompensationTaskMapper;
import com.xxl.job.core.handler.annotation.XxlJob;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * Replays marketing decisions that failed after the event transaction committed.
 *
 * <p>Kafka owns the event write path: a persistence failure is thrown and the record is
 * redelivered. This job owns only the post-commit decision path, so one continuously
 * failing decision cannot block its Kafka partition. The canonical event is reloaded from
 * {@code user_event}; the table stores no payload. Replay runs the decision only, never
 * the hourly metric, click fact or attribution task.</p>
 *
 * <p>Per execution: recover stale PROCESSING rows, fail exhausted rows, claim one due
 * PENDING task in a short transaction, replay outside that transaction, then finish with
 * an ownership-fenced update.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CompensationJob {

    static final int BASE_BACKOFF_SECONDS = 30;
    static final int STALE_LOCK_MINUTES = 5;

    private final DataCompensationTaskMapper compensationTaskMapper;
    private final CompensationClaimService compensationClaimService;
    private final EventPersistenceService eventPersistenceService;
    private final DecisionEngine decisionEngine;

    @XxlJob("compensationJob")
    public void execute() {
        log.info("CompensationJob started");

        LocalDateTime now = LocalDateTime.now().withNano(0);
        LocalDateTime staleBefore = now.minusMinutes(STALE_LOCK_MINUTES);
        int recovered = compensationTaskMapper.recoverStaleUnderBudget(
                now, staleBefore, CompensationClaimService.MAX_RETRY);
        int staleExhausted = compensationTaskMapper.failStaleExhausted(
                staleBefore, CompensationClaimService.MAX_RETRY);
        int pendingExhausted = compensationTaskMapper.failExhaustedPending(
                CompensationClaimService.MAX_RETRY);
        if (recovered + staleExhausted + pendingExhausted > 0) {
            log.warn("Compensation recovery: requeued={}, staleExhausted={}, pendingExhausted={}",
                    recovered, staleExhausted, pendingExhausted);
        }

        DataCompensationTask task = compensationClaimService.claimOne();
        if (task == null) {
            return;
        }

        try {
            EventPersistenceService.PersistResult canonical =
                    eventPersistenceService.loadCanonical(task.getEventId());
            decisionEngine.evaluate(canonical.context());
        } catch (Exception e) {
            log.error("Compensation replay failed: eventId={}, exception={}",
                    task.getEventId(), e.getClass().getSimpleName());
            recordFailure(task, e);
            return;
        }

        // Status persistence is deliberately outside the replay try block: a DB failure
        // while closing a successful replay must not be counted as another replay failure.
        finish(task, CompensationStatus.DONE, task.getRetryCount(), null, null);
    }

    private void recordFailure(DataCompensationTask task, Exception failure) {
        int attempt = (task.getRetryCount() == null ? 0 : task.getRetryCount()) + 1;
        boolean exhausted = attempt >= CompensationClaimService.MAX_RETRY;
        int delaySeconds = exhausted ? 0 : BASE_BACKOFF_SECONDS << (attempt - 1);
        LocalDateTime nextRetryAt = exhausted ? null
                : LocalDateTime.now().withNano(0).plusSeconds(delaySeconds);

        finish(task, exhausted ? CompensationStatus.FAILED : CompensationStatus.PENDING,
                attempt, failureCode(failure), nextRetryAt);
    }

    /**
     * Ownership fence: a recovered and re-claimed task has a different lease, so this
     * update affects zero rows and the stale executor cannot overwrite the new outcome.
     */
    private void finish(DataCompensationTask task, CompensationStatus status, int retryCount,
                        String error, LocalDateTime nextRetryAt) {
        int updated = compensationTaskMapper.finishAttempt(task, status.name(), retryCount, error, nextRetryAt);
        if (updated == 1) {
            log.info("Compensation task {} finished as {}", task.getEventId(), status);
        } else {
            log.warn("Compensation task {} lost ownership before finish; result not written",
                    task.getEventId());
        }
    }

    /** Store a stable error code, never a raw SQL message that might echo row data. */
    private String failureCode(Exception failure) {
        if (failure instanceof IllegalStateException
                && "CANONICAL_EVENT_MISSING".equals(failure.getMessage())) {
            return "CANONICAL_EVENT_MISSING";
        }
        return failure.getClass().getSimpleName();
    }
}
