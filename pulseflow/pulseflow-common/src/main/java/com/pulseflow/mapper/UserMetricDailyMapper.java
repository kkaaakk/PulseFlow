package com.pulseflow.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.pulseflow.entity.UserMetricDaily;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.time.LocalDateTime;

@Mapper
@Repository
public interface UserMetricDailyMapper extends BaseMapper<UserMetricDaily> {
    @Insert("""
            INSERT INTO user_metric_daily (user_id, metric_date, event_type, event_count, duration_sum, amount_sum)
            SELECT user_id, DATE(metric_hour), event_type,
                   SUM(event_count), SUM(duration_sum), SUM(amount_sum)
            FROM user_metric_hourly
            WHERE metric_hour >= #{from} AND metric_hour < #{until}
            GROUP BY DATE(metric_hour), user_id, event_type
            ON DUPLICATE KEY UPDATE
                event_count = VALUES(event_count),
                duration_sum = VALUES(duration_sum),
                amount_sum = VALUES(amount_sum)
            """)
    int rebuild(@Param("from") LocalDateTime from, @Param("until") LocalDateTime until);

    @Delete("DELETE FROM user_metric_daily WHERE metric_date >= #{today}")
    int deleteOpenDays(LocalDate today);

    @Insert("""
            INSERT INTO user_metric_job_day (job_name, business_date) VALUES ('dailyMetricJob', #{today})
            ON DUPLICATE KEY UPDATE business_date = GREATEST(business_date, VALUES(business_date))
            """)
    void markReady(LocalDate today);

    @Select("""
            SELECT EXISTS (SELECT 1 FROM user_metric_job_day
                WHERE job_name = 'dailyMetricJob' AND business_date = #{today})
            """)
    boolean isReady(LocalDate today);
}
