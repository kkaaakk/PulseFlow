package com.pulseflow.campaign.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.pulseflow.common.enums.CampaignStatus;
import com.pulseflow.common.enums.TriggerType;
import com.pulseflow.entity.Campaign;
import com.pulseflow.entity.CampaignRule;
import com.pulseflow.mapper.CampaignMapper;
import com.pulseflow.mapper.CampaignRuleMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
public class CampaignConfigQueries {
    private final CampaignMapper campaigns;
    private final CampaignRuleMapper rules;
    private final CampaignConfigMetrics metrics;

    List<CampaignConfig> findCampaigns(TriggerType trigger, String eventType) {
        metrics.campaignQuery.increment();
        return campaigns.selectList(new LambdaQueryWrapper<Campaign>()
                        .eq(Campaign::getStatus, CampaignStatus.ACTIVE.name())
                        .eq(Campaign::getTriggerType, trigger.name())
                        .apply("FIND_IN_SET({0}, event_types) > 0", eventType))
                .stream().map(campaign -> new CampaignConfig(campaign, List.of())).toList();
    }

    List<CampaignConfig> findJoined(TriggerType trigger, String eventType) {
        if (trigger == TriggerType.DELAYED) {
            return findCampaigns(trigger, eventType);
        }
        metrics.joinQuery.increment();
        return campaigns.selectEventConfigs(eventType).stream()
                .map(row -> new CampaignConfig(row.getCampaign(), row.getRules())).toList();
    }

    /** A shared cache must never be populated from an enclosing transaction's older read view. */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, readOnly = true)
    public List<CampaignConfig> findCommitted(TriggerType trigger, String eventType) {
        return findJoined(trigger, eventType);
    }

    List<CampaignRule> enabledEventRules(Long campaignId) {
        return rules.selectList(enabledRules(campaignId).orderByAsc(CampaignRule::getId));
    }

    List<CampaignRule> enabledScheduledRules(Long campaignId) {
        return rules.selectList(enabledRules(campaignId));
    }

    private LambdaQueryWrapper<CampaignRule> enabledRules(Long campaignId) {
        return new LambdaQueryWrapper<CampaignRule>()
                .eq(CampaignRule::getCampaignId, campaignId)
                .eq(CampaignRule::getEnabled, 1)
                .orderByAsc(CampaignRule::getPriority);
    }
}
