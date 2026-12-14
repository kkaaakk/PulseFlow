package com.pulseflow.campaign.config;

import com.pulseflow.entity.Campaign;
import com.pulseflow.entity.CampaignRule;

import java.util.List;
import java.util.Objects;

public record CampaignConfig(Campaign campaign, List<CampaignRule> rules) {
    public CampaignConfig {
        Objects.requireNonNull(campaign);
        rules = List.copyOf(rules);
    }

    /** Entity copies keep callers from mutating a snapshot shared by Caffeine. */
    CampaignConfig detached() {
        return new CampaignConfig(campaign.toBuilder().build(),
                rules.stream().map(rule -> rule.toBuilder().build()).toList());
    }
}
