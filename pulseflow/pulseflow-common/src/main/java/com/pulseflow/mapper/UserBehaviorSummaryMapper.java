package com.pulseflow.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.pulseflow.entity.UserBehaviorSummary;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

@Mapper
@Repository
public interface UserBehaviorSummaryMapper extends BaseMapper<UserBehaviorSummary> {
    String USER_IDS = """
            <foreach collection="userIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            """;

    @Select("""
            <script>
            WITH additive AS (
                SELECT user_id,
                       COUNT(DISTINCT CASE WHEN event_type IN ('CONTENT_VIEW', 'ADD_CART')
                                           AND event_count > 0 THEN metric_day END) AS active_days,
                       SUM(CASE WHEN event_type = 'ORDER_PAID' THEN COALESCE(amount_sum, 0) ELSE 0 END) AS spend
                FROM (
                    SELECT user_id, metric_date AS metric_day, event_type, event_count, amount_sum
                    FROM user_metric_daily
                    WHERE metric_date >= DATE(#{from}) AND metric_date &lt; DATE(#{today})
                      AND (event_type = 'ORDER_PAID'
                           OR (metric_date >= DATE(#{activityStart}) AND event_type IN ('CONTENT_VIEW', 'ADD_CART')))
                      AND user_id IN
            """ + USER_IDS + """
                    UNION ALL
                    SELECT user_id, DATE(metric_hour) AS metric_day, event_type, event_count, amount_sum
                    FROM user_metric_hourly
                    WHERE metric_hour >= #{today} AND metric_hour &lt; #{until}
                      AND event_type IN ('CONTENT_VIEW', 'ADD_CART', 'ORDER_PAID')
                      AND user_id IN
            """ + USER_IDS + """
                ) buckets
                GROUP BY user_id
            )
            SELECT user_id, 'active_days_7d' AS metric_type, active_days AS metric_value FROM additive
            UNION ALL
            SELECT user_id, 'spend_30d', spend FROM additive
            UNION ALL
            SELECT e.user_id, 'order_count_30d',
                   COUNT(DISTINCT IF(e.paid_order_id IS NULL,
                       CONCAT('event:', e.event_id), CONCAT('order:', e.paid_order_id)))
            """ + UserEventMapper.PAID_FACTS + " AND " + UserEventMapper.FIRST_PAID_IN_WINDOW + """
              AND e.user_id IN
            """ + USER_IDS + """
            GROUP BY e.user_id
            </script>
            """)
    List<UserBehaviorSummary> calculateWindows(@Param("userIds") List<Long> userIds,
                                                @Param("from") LocalDateTime from,
                                                @Param("activityStart") LocalDateTime activityStart,
                                                @Param("today") LocalDateTime today,
                                                @Param("until") LocalDateTime until);

    @Insert("""
            <script>
            INSERT INTO user_behavior_summary (user_id, metric_type, metric_value, calculated_at, window_start, window_end)
            VALUES
            <foreach collection="rows" item="row" separator=",">
                (#{row.userId}, #{row.metricType}, #{row.metricValue},
                 #{row.calculatedAt}, #{row.windowStart}, #{row.windowEnd})
            </foreach>
            ON DUPLICATE KEY UPDATE metric_value = VALUES(metric_value), calculated_at = VALUES(calculated_at),
                window_start = VALUES(window_start), window_end = VALUES(window_end)
            </script>
            """)
    int upsertWindows(@Param("rows") List<UserBehaviorSummary> rows);

    @Select("""
            <script>
            SELECT user_id, metric_type, metric_value, calculated_at
            FROM (
                SELECT user_id, metric_type, metric_value, calculated_at,
                       COUNT(*) OVER (PARTITION BY user_id, calculated_at) AS metric_count
                FROM user_behavior_summary
                WHERE user_id IN
            """ + USER_IDS + """
                  AND calculated_at >= #{earliest} AND calculated_at &lt;= #{now}
                  AND metric_value IS NOT NULL
                  AND window_end = DATE_ADD(DATE(calculated_at), INTERVAL 1 DAY)
                  AND ((metric_type = 'active_days_7d'
                        AND window_start = DATE_SUB(DATE(calculated_at), INTERVAL 6 DAY))
                    OR (metric_type IN ('order_count_30d', 'spend_30d')
                        AND window_start = DATE_SUB(DATE(calculated_at), INTERVAL 29 DAY)))
            ) valid WHERE metric_count = 3
            </script>
            """)
    List<UserBehaviorSummary> selectFreshWindows(@Param("userIds") List<Long> userIds,
                                                 @Param("earliest") LocalDateTime earliest,
                                                 @Param("now") LocalDateTime now);

    @Insert("""
            INSERT INTO user_metric_job_day (job_name, business_date) VALUES ('windowMetricJob', #{today})
            ON DUPLICATE KEY UPDATE business_date = GREATEST(business_date, VALUES(business_date))
            """)
    void markReady(LocalDate today);
}
