package com.pulseflow.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.pulseflow.entity.DataCompensationTask;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;

@Mapper
@Repository
public interface DataCompensationTaskMapper extends BaseMapper<DataCompensationTask> {

    /**
     * Record a failed decision. A duplicate delivery must never reset an existing
     * retry budget, lease or backoff, so the conflict clause is a deliberate no-op.
     */
    @Insert("""
            INSERT INTO data_compensation_task (event_id, status, retry_count, next_retry_at, last_error)
            VALUES (#{eventId}, 'PENDING', 0, #{now}, 'MARKETING_DECISION_FAILED')
            ON DUPLICATE KEY UPDATE event_id = VALUES(event_id)
            """)
    int ensurePending(@Param("eventId") String eventId, @Param("now") LocalDateTime now);

    /**
     * Claim one due PENDING task. {@code FOR UPDATE SKIP LOCKED} keeps the claim
     * transaction short and lets concurrent executors move on to other rows.
     */
    @Select("""
            SELECT * FROM data_compensation_task
            WHERE status = 'PENDING' AND next_retry_at <= #{now} AND retry_count < #{maxRetry}
            ORDER BY id ASC
            LIMIT 1 FOR UPDATE SKIP LOCKED
            """)
    DataCompensationTask selectOneDueForUpdate(@Param("now") LocalDateTime now,
                                               @Param("maxRetry") int maxRetry);

    @Update("UPDATE data_compensation_task SET status = 'PROCESSING', locked_at = #{lockedAt} "
            + "WHERE id = #{id} AND status = 'PENDING'")
    int markProcessing(@Param("id") Long id, @Param("lockedAt") LocalDateTime lockedAt);

    /**
     * Finish a claimed attempt only while the caller still owns it. A stale executor
     * whose lease was recovered and re-claimed cannot overwrite the new result.
     */
    @Update("""
            UPDATE data_compensation_task
            SET status = #{status}, retry_count = #{retryCount}, last_error = #{error},
                locked_at = NULL, next_retry_at = #{nextRetryAt}
            WHERE id = #{claim.id} AND status = 'PROCESSING'
              AND retry_count = #{claim.retryCount} AND locked_at = #{claim.lockedAt}
            """)
    int finishAttempt(@Param("claim") DataCompensationTask claim, @Param("status") String status,
                      @Param("retryCount") int retryCount, @Param("error") String error,
                      @Param("nextRetryAt") LocalDateTime nextRetryAt);

    /** A crashed executor consumes one attempt and becomes claimable again immediately. */
    @Update("""
            UPDATE data_compensation_task
            SET status = 'PENDING', retry_count = retry_count + 1, locked_at = NULL,
                next_retry_at = #{now}, last_error = 'STALE_PROCESSING'
            WHERE status = 'PROCESSING' AND locked_at < #{staleBefore} AND retry_count < #{maxRetry}
            """)
    int recoverStaleUnderBudget(@Param("now") LocalDateTime now,
                                @Param("staleBefore") LocalDateTime staleBefore,
                                @Param("maxRetry") int maxRetry);

    /** A crash on the final attempt still leaves a visible terminal row. */
    @Update("""
            UPDATE data_compensation_task
            SET status = 'FAILED', locked_at = NULL, next_retry_at = NULL,
                last_error = 'STALE_PROCESSING_EXHAUSTED'
            WHERE status = 'PROCESSING' AND locked_at < #{staleBefore} AND retry_count >= #{maxRetry}
            """)
    int failStaleExhausted(@Param("staleBefore") LocalDateTime staleBefore,
                           @Param("maxRetry") int maxRetry);

    @Update("""
            UPDATE data_compensation_task
            SET status = 'FAILED', next_retry_at = NULL, last_error = 'RETRY_EXHAUSTED'
            WHERE status = 'PENDING' AND retry_count >= #{maxRetry}
            """)
    int failExhaustedPending(@Param("maxRetry") int maxRetry);
}
