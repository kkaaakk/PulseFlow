package com.pulseflow.campaign.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.pulseflow.common.enums.CampaignStatus;
import com.pulseflow.common.enums.TriggerType;
import com.pulseflow.entity.Campaign;
import com.pulseflow.entity.CampaignRule;
import com.pulseflow.mapper.CampaignMapper;
import com.pulseflow.mapper.CampaignRuleMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.function.Supplier;

@Service
@RequiredArgsConstructor
@EnableConfigurationProperties(CampaignConfigProperties.class)
public class CampaignConfigService {
    private final CampaignMapper campaigns;
    private final CampaignRuleMapper rules;
    private final CampaignConfigCache cache;
    private final CampaignConfigMetrics metrics;

    public List<CampaignConfig> eventCandidates(String eventType) {
        return candidates(TriggerType.EVENT, eventType, () -> {
            metrics.joinQuery.increment();
            return campaigns.selectEventConfigs(eventType).stream()
                    .map(row -> new CampaignConfig(row.getCampaign(), row.getRules())).toList();
        });
    }

    public List<CampaignConfig> delayedCandidates(String eventType) {
        return candidates(TriggerType.DELAYED, eventType, () -> {
            metrics.campaignQuery.increment();
            return campaigns.selectList(new LambdaQueryWrapper<Campaign>()
                            .eq(Campaign::getStatus, CampaignStatus.ACTIVE.name())
                            .eq(Campaign::getTriggerType, TriggerType.DELAYED.name())
                            .isNull(Campaign::getSourceDraftId)
                            .isNull(Campaign::getApprovalStatus)
                            .apply("FIND_IN_SET({0}, event_types) > 0", eventType))
                    .stream().map(campaign -> new CampaignConfig(campaign, List.of())).toList();
        });
    }

    private List<CampaignConfig> candidates(TriggerType trigger, String eventType, Supplier<List<CampaignConfig>> query) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalTransactionStateException("Campaign configuration must be loaded outside a transaction");
        }
        return metrics.candidateRead.record(() -> eventType == null ? query.get() : cache.read(trigger, eventType, query));
    }

    public List<CampaignRule> scheduledRules(Long campaignId) {
        return rules.selectList(new LambdaQueryWrapper<CampaignRule>()
                .eq(CampaignRule::getCampaignId, campaignId)
                .eq(CampaignRule::getEnabled, 1)
                .orderByAsc(CampaignRule::getPriority));
    }
}
