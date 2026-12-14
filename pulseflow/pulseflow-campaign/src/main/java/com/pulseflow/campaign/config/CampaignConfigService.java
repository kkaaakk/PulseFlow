package com.pulseflow.campaign.config;

import com.pulseflow.common.enums.TriggerType;
import com.pulseflow.entity.CampaignRule;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@RequiredArgsConstructor
@EnableConfigurationProperties(CampaignConfigProperties.class)
public class CampaignConfigService {
    private final CampaignConfigProperties properties;
    private final CampaignConfigQueries queries;
    private final CampaignConfigCache cache;
    private final CampaignConfigMetrics metrics;

    public List<CampaignConfig> eventCandidates(String eventType) {
        return candidates(TriggerType.EVENT, eventType);
    }

    public List<CampaignConfig> delayedCandidates(String eventType) {
        return candidates(TriggerType.DELAYED, eventType);
    }

    private List<CampaignConfig> candidates(TriggerType trigger, String eventType) {
        return metrics.candidateRead.record(() -> switch (properties.configMode()) {
            case ORIGINAL -> queries.findCampaigns(trigger, eventType);
            case MYSQL_JOIN -> queries.findJoined(trigger, eventType);
            case REDIS, CAFFEINE, MULTI_LEVEL -> eventType == null ? queries.findJoined(trigger, null)
                    : cache.read(trigger, eventType, () -> queries.findCommitted(trigger, eventType));
        });
    }

    /** Called after the activity window check, preserving ORIGINAL's per-candidate SQL short circuit. */
    public List<CampaignRule> eventRules(CampaignConfig config) {
        return metrics.ruleRead.record(() -> {
            if (properties.configMode() == CampaignConfigProperties.Mode.ORIGINAL) {
                metrics.ruleQuery.increment();
                return queries.enabledEventRules(config.campaign().getId());
            }
            return config.rules();
        });
    }

    public List<CampaignRule> scheduledRules(Long campaignId) {
        return queries.enabledScheduledRules(campaignId);
    }
}
