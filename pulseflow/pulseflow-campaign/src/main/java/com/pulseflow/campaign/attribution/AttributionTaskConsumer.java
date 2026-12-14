package com.pulseflow.campaign.attribution;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Scans MySQL for due attribution tasks and runs each one in its own short transaction.
 *
 * <p>There is no Redis queue to claim from and no reconciliation pass: the durable
 * {@code attribution_task} row is the schedule. Concurrent instances may select the same
 * id, but the business transaction takes the row lock and only the first owner can move
 * the task from PENDING, so the second sees a terminal row and writes nothing.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AttributionTaskConsumer {

    private static final int BATCH_SIZE = 100;

    private final AttributionService attributionService;

    @Scheduled(fixedDelay = 30000, initialDelay = 5000)
    public void processDueTasks() {
        List<String> due;
        try {
            due = attributionService.findDueTargetEventIds(BATCH_SIZE);
        } catch (Exception e) {
            log.error("Attribution due scan failed: {}", e.getMessage(), e);
            return;
        }
        if (due.isEmpty()) {
            return;
        }

        log.info("Processing {} due attribution tasks", due.size());
        for (String targetEventId : due) {
            try {
                attributionService.executeAttribution(targetEventId);
            } catch (Exception e) {
                log.error("Attribution matching failed for {}: {}", targetEventId, e.getMessage(), e);
                Integer observedRound = e instanceof AttributionService.AttributionExecutionFailure failure
                        ? failure.getObservedRetryCount() : null;
                try {
                    // Separate transaction: the failed business transaction already rolled back.
                    attributionService.recordFailure(targetEventId, observedRound, e);
                } catch (Exception recordException) {
                    // The row stays PENDING and due; the next scan retries it.
                    log.error("Failed to record attribution failure for {}: {}", targetEventId,
                            recordException.getMessage(), recordException);
                }
            }
        }
    }
}
