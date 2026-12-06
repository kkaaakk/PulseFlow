package com.pulseflow.job.handler;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.pulseflow.common.util.BehaviorWindow;
import com.pulseflow.entity.UserBehaviorSummary;
import com.pulseflow.entity.UserProfile;
import com.pulseflow.mapper.UserBehaviorSummaryMapper;
import com.pulseflow.mapper.UserMetricDailyMapper;
import com.pulseflow.mapper.UserProfileMapper;
import com.pulseflow.profile.service.ProfileService;
import com.xxl.job.core.handler.annotation.XxlJob;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor
public class WindowMetricJob {

    private static final int PAGE_SIZE = 500;

    private final UserBehaviorSummaryMapper summaries;
    private final UserMetricDailyMapper dailyMetrics;
    private final UserProfileMapper users;
    private final ProfileService profileService;
    private final PlatformTransactionManager transactionManager;

    @XxlJob("windowMetricJob")
    public void execute() {
        calculate(LocalDateTime.now());
    }

    public void calculate(LocalDateTime now) {
        LocalDateTime calculatedAt = now.truncatedTo(ChronoUnit.SECONDS);
        BehaviorWindow window = new BehaviorWindow(now.toLocalDate());
        if (!dailyMetrics.isReady(window.today())) {
            log.info("Deferring {} window metrics until the daily rollup commits", window.today());
            return;
        }

        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        Long highWatermark = users.selectHighWatermark();
        long lastId = 0;
        int processed = 0;
        while (highWatermark != null && lastId < highWatermark) {
            List<UserProfile> page = users.selectList(new LambdaQueryWrapper<UserProfile>()
                    .select(UserProfile::getId, UserProfile::getUserId)
                    .gt(UserProfile::getId, lastId)
                    .le(UserProfile::getId, highWatermark)
                    .orderByAsc(UserProfile::getId)
                    .last("LIMIT " + PAGE_SIZE));
            if (page.isEmpty()) break;
            List<Long> userIds = page.stream().map(UserProfile::getUserId).toList();
            var metrics = transaction.execute(status -> calculatePage(userIds, window, calculatedAt));
            profileService.cacheWindowMetrics(metrics, calculatedAt);
            processed += userIds.size();
            lastId = page.get(page.size() - 1).getId();
        }
        summaries.markReady(window.today());
        log.info("Window metrics refreshed for {} users on {}", processed, window.today());
    }

    private Map<Long, Map<String, BigDecimal>> calculatePage(List<Long> userIds, BehaviorWindow window,
                                                             LocalDateTime calculatedAt) {
        Map<Long, Map<String, BigDecimal>> metrics = new LinkedHashMap<>();
        userIds.forEach(id -> metrics.put(id, new HashMap<>()));
        for (UserBehaviorSummary row : summaries.calculateWindows(userIds, window.purchaseStart(),
                window.activityStart(), window.today().atStartOfDay(), window.endExclusive())) {
            metrics.get(row.getUserId()).put(row.getMetricType(), row.getMetricValue());
        }
        List<UserBehaviorSummary> rows = new ArrayList<>(userIds.size() * BehaviorWindow.METRIC_TYPES.size());
        metrics.forEach((userId, values) -> {
            for (String type : BehaviorWindow.METRIC_TYPES) {
                BigDecimal value = values.computeIfAbsent(type, ignored -> BigDecimal.ZERO);
                rows.add(UserBehaviorSummary.builder()
                        .userId(userId).metricType(type).metricValue(value).calculatedAt(calculatedAt)
                        .windowStart(BehaviorWindow.ACTIVE_DAYS.equals(type) ? window.activityStart() : window.purchaseStart())
                        .windowEnd(window.endExclusive()).build());
            }
        });
        summaries.upsertWindows(rows);
        return metrics;
    }
}
