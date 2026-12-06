package com.pulseflow.job.handler;

import com.pulseflow.common.util.BehaviorWindow;
import com.pulseflow.mapper.UserMetricDailyMapper;
import com.xxl.job.core.context.XxlJobHelper;
import com.xxl.job.core.handler.annotation.XxlJob;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;

@Slf4j
@Component
@RequiredArgsConstructor
public class DailyMetricJob {

    private final UserMetricDailyMapper dailyMetrics;
    private final PlatformTransactionManager transactionManager;

    @XxlJob("dailyMetricJob")
    public void execute() {
        LocalDate today = LocalDate.now();
        String parameter = XxlJobHelper.getJobParam();
        if (parameter == null || parameter.isBlank()) {
            rebuildRecentDays(today);
        } else {
            rebuildDate(LocalDate.parse(parameter.trim()), today);
        }
    }

    public void rebuildRecentDays(LocalDate today) {
        BehaviorWindow window = new BehaviorWindow(today);
        int updated = transaction().execute(status -> {
            int rows = dailyMetrics.rebuild(window.purchaseStart(), today.atStartOfDay());
            dailyMetrics.deleteOpenDays(today);
            dailyMetrics.markReady(today);
            return rows;
        });
        log.info("Daily metrics rebuilt through {}, rows affected: {}", today.minusDays(1), updated);
    }

    private void rebuildDate(LocalDate date, LocalDate today) {
        if (!date.isBefore(today)) {
            throw new IllegalArgumentException("Only completed calendar days can be rebuilt");
        }
        int updated = transaction().execute(status ->
                dailyMetrics.rebuild(date.atStartOfDay(), date.plusDays(1).atStartOfDay()));
        log.info("Daily metrics rebuilt for {}, rows affected: {}", date, updated);
    }

    private TransactionTemplate transaction() {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return transaction;
    }
}
