package com.pulseflow.campaign.analytics;

import com.pulseflow.campaign.dsl.CampaignDsl;
import com.pulseflow.campaign.preview.SqlAudiencePreviewService;
import com.pulseflow.common.util.BehaviorWindow;
import com.pulseflow.profile.service.ProfileService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** Aggregate the same SCHEDULED audience as the preview, without exposing user IDs. */
@Service
@RequiredArgsConstructor
public class AudienceMetricsAggregator {

    private static final int PAGE_SIZE = 500;

    private final SqlAudiencePreviewService preview;
    private final ProfileService profileService;

    public AudienceMetrics aggregate(CampaignDsl dsl) {
        LocalDateTime now = LocalDateTime.now();
        List<Long> candidates = preview.enabledCandidateIds();
        List<Long> matched = preview.match(dsl, candidates, now);
        if (matched.isEmpty()) return AudienceMetrics.builder().audienceCount(0).build();

        Totals audience = summarize(matched, now);
        Totals baseline = summarize(candidates, now);
        AudienceMetrics.AudienceMetricsBuilder result = AudienceMetrics.builder().audienceCount(matched.size());
        if (audience.measured() == matched.size()) {
            result.activeRate7d(average(BigDecimal.valueOf(audience.active()), matched.size(), 4))
                    .averageSpend30d(average(audience.spend(), matched.size(), 2))
                    .averageOrderCount30d(average(audience.orders(), matched.size(), 2));
        }
        if (baseline.measured() == candidates.size()) {
            result.baseline(Map.of(
                    "activeRate7d", average(BigDecimal.valueOf(baseline.active()), candidates.size(), 4),
                    "averageSpend30d", average(baseline.spend(), candidates.size(), 2),
                    "averageOrderCount30d", average(baseline.orders(), candidates.size(), 2)));
        }
        return result.build();
    }

    private Totals summarize(List<Long> userIds, LocalDateTime now) {
        int active = 0;
        int measured = 0;
        BigDecimal orders = BigDecimal.ZERO;
        BigDecimal spend = BigDecimal.ZERO;
        for (int offset = 0; offset < userIds.size(); offset += PAGE_SIZE) {
            List<Long> page = userIds.subList(offset, Math.min(offset + PAGE_SIZE, userIds.size()));
            for (var metrics : profileService.readCurrentWindowMetrics(page, now).values()) {
                measured++;
                if (metrics.get(BehaviorWindow.ACTIVE_DAYS).signum() > 0) active++;
                orders = orders.add(metrics.get(BehaviorWindow.ORDER_COUNT));
                spend = spend.add(metrics.get(BehaviorWindow.SPEND));
            }
        }
        return new Totals(measured, active, orders, spend);
    }

    private BigDecimal average(BigDecimal total, int size, int scale) {
        return total.divide(BigDecimal.valueOf(size), scale, RoundingMode.HALF_UP);
    }

    private record Totals(int measured, int active, BigDecimal orders, BigDecimal spend) {}
}
