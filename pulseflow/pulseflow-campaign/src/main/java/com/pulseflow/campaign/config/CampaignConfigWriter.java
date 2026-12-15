package com.pulseflow.campaign.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.pulseflow.common.enums.CampaignStatus;
import com.pulseflow.entity.Campaign;
import com.pulseflow.entity.CampaignRule;
import com.pulseflow.mapper.CampaignMapper;
import com.pulseflow.mapper.CampaignRuleMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** Shared persistence entry points for changes to decision configuration. */
@Service
@Transactional
@RequiredArgsConstructor
public class CampaignConfigWriter {
    private final CampaignMapper campaigns;
    private final CampaignRuleMapper rules;
    private final ApplicationEventPublisher events;

    public void createCampaign(Campaign campaign, List<CampaignRule> initialRules) {
        campaigns.insert(campaign);
        for (CampaignRule rule : initialRules) {
            rule.setCampaignId(campaign.getId());
            rules.insert(rule);
        }
        events.publishEvent(new CampaignConfigChanged());
    }

    public boolean updateCampaign(Campaign campaign) {
        return publishChange(campaigns.updateById(campaign));
    }

    public boolean setCampaignStatus(Long id, CampaignStatus status) {
        return publishChange(campaigns.update(null, new LambdaUpdateWrapper<Campaign>()
                .eq(Campaign::getId, id).set(Campaign::getStatus, status.name())));
    }

    public boolean deleteCampaign(Long id) {
        int deleted = campaigns.deleteById(id);
        if (deleted > 0) {
            rules.delete(new LambdaQueryWrapper<CampaignRule>().eq(CampaignRule::getCampaignId, id));
        }
        return publishChange(deleted);
    }

    public boolean createRule(CampaignRule rule) {
        return publishChange(rules.insert(rule));
    }

    public boolean updateRule(CampaignRule rule) {
        return publishChange(rules.updateById(rule));
    }

    public boolean setRuleEnabled(Long id, boolean enabled) {
        return publishChange(rules.update(null, new LambdaUpdateWrapper<CampaignRule>()
                .eq(CampaignRule::getId, id).set(CampaignRule::getEnabled, enabled ? 1 : 0)));
    }

    public boolean deleteRule(Long id) {
        return publishChange(rules.deleteById(id));
    }

    private boolean publishChange(int affectedRows) {
        if (affectedRows == 0) return false;
        events.publishEvent(new CampaignConfigChanged());
        return true;
    }
}
