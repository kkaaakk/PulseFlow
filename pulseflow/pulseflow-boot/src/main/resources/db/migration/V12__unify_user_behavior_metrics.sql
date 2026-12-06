-- Keep the latest valid natural-day window per metric. Retain the latest
-- legacy row when a metric has no valid natural-day result.
DELETE summary
FROM user_behavior_summary summary
JOIN (
    SELECT id, ROW_NUMBER() OVER (
        PARTITION BY user_id, metric_type
        ORDER BY CASE
            WHEN metric_type IN ('active_days_7d', 'order_count_30d', 'spend_30d')
             AND metric_value IS NOT NULL
             AND window_end = DATE(window_end)
             AND calculated_at >= DATE_SUB(window_end, INTERVAL 1 DAY)
             AND calculated_at < window_end
             AND window_start = DATE_SUB(window_end, INTERVAL IF(metric_type = 'active_days_7d', 7, 30) DAY)
            THEN 0 ELSE 1 END,
            calculated_at DESC, id DESC
    ) AS row_num
    FROM user_behavior_summary
) ranked ON ranked.id = summary.id
WHERE ranked.row_num > 1;

ALTER TABLE user_behavior_summary
    DROP KEY uk_user_metric_calc,
    DROP KEY idx_user_metric_type,
    DROP KEY idx_metric_calculated_at,
    MODIFY COLUMN metric_type VARCHAR(32) NOT NULL COMMENT '营销窗口指标代码',
    ADD UNIQUE KEY uk_user_metric (user_id, metric_type);

-- One day can contain 24 valid hourly amounts.
ALTER TABLE user_metric_daily
    MODIFY COLUMN amount_sum DECIMAL(20,2) DEFAULT 0.00;

-- A completed day is recorded even when its source tables are empty.
CREATE TABLE user_metric_job_day (
    job_name VARCHAR(32) PRIMARY KEY,
    business_date DATE NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='指标任务最近完成的业务日期';
