package com.pulseflow.job.service;

import com.pulseflow.entity.DataCompensationTask;
import com.pulseflow.mapper.DataCompensationTaskMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * Claims one due marketing-decision compensation task inside its own short transaction.
 *
 * <p>The claim is separated from the replay because the replay calls external systems and
 * must run outside the row-lock transaction. {@code FOR UPDATE SKIP LOCKED} lets parallel
 * executors take different rows instead of blocking on the same one.</p>
 */
@Service
@RequiredArgsConstructor
public class CompensationClaimService {

    /** Retry budget shared with {@code CompensationJob} when it schedules backoff. */
    public static final int MAX_RETRY = 5;

    private final DataCompensationTaskMapper compensationTaskMapper;

    /**
     * Atomically move the oldest due PENDING task to PROCESSING.
     *
     * @return the claimed task with its lease timestamp, or {@code null} when nothing is due
     */
    @Transactional
    public DataCompensationTask claimOne() {
        LocalDateTime now = LocalDateTime.now().withNano(0);
        DataCompensationTask task = compensationTaskMapper.selectOneDueForUpdate(now, MAX_RETRY);
        if (task == null) {
            return null;
        }

        // DATETIME has second precision; keep the in-memory lease identical to the stored
        // value so finishAttempt's ownership fence matches exactly.
        LocalDateTime lockedAt = LocalDateTime.now().withNano(0);
        if (compensationTaskMapper.markProcessing(task.getId(), lockedAt) != 1) {
            throw new IllegalStateException("Compensation claim did not update the locked row");
        }
        task.setStatus("PROCESSING");
        task.setLockedAt(lockedAt);
        return task;
    }
}
