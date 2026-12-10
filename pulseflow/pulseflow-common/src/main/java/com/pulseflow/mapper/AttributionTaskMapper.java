package com.pulseflow.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.pulseflow.entity.AttributionTask;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
@Repository
public interface AttributionTaskMapper extends BaseMapper<AttributionTask> {
    @Select("SELECT * FROM attribution_task WHERE target_event_id = #{eventId} FOR UPDATE")
    AttributionTask selectTargetForUpdate(@Param("eventId") String eventId);

    @Select("SELECT * FROM attribution_task WHERE target_event_id = #{eventId}")
    AttributionTask selectByTargetEventId(@Param("eventId") String eventId);

    /** A legacy event may already have a task or a retained result, even before the order key existed. */
    @Select("""
            SELECT e.event_id
            FROM user_event e
            LEFT JOIN attribution_task task ON task.target_event_id = e.event_id
            LEFT JOIN attribution_record result ON result.target_event_id = e.event_id
            WHERE e.user_id = #{userId} AND e.paid_order_id = #{orderId}
              AND (task.id IS NOT NULL OR result.id IS NOT NULL)
            ORDER BY e.id
            LIMIT 1
            """)
    String selectExistingOrderTarget(@Param("userId") Long userId, @Param("orderId") String orderId);

    /**
     * Bounded scan of due PENDING tasks. The cutoff is bound from the application so the
     * comparison uses the same clock/time zone as the stored values; the row lock is taken
     * later, inside the short business transaction, so concurrent instances serialize on
     * the same task instead of duplicating its result.
     */
    @Select("SELECT target_event_id FROM attribution_task "
            + "WHERE status = 'PENDING' AND next_retry_at <= #{now} "
            + "ORDER BY next_retry_at, id LIMIT #{limit}")
    List<String> selectDueTargetEventIds(@Param("now") LocalDateTime now, @Param("limit") int limit);

    /**
     * Record one failed execution without touching a terminal row. The caller computes the
     * attempt number and backoff so the statement has no assignment-order dependency.
     */
    @Update("""
            UPDATE attribution_task
            SET retry_count = #{retryCount}, status = #{status},
                next_retry_at = #{nextRetryAt}, last_error = #{error}
            WHERE target_event_id = #{targetEventId} AND status = 'PENDING'
            """)
    int recordFailure(@Param("targetEventId") String targetEventId, @Param("status") String status,
                      @Param("retryCount") int retryCount, @Param("nextRetryAt") LocalDateTime nextRetryAt,
                      @Param("error") String error);
}
